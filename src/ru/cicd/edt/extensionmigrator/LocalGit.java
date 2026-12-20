package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.*;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.merge.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;

/** Local operations only. Use the same JGit bundle as EDT. */
final class LocalGit {
    private static Repository open(Path root) throws IOException {
        Repository repo = new FileRepositoryBuilder().setMustExist(true).findGitDir(root.toFile()).build();
        if (!repo.isBare() && repo.getWorkTree().toPath().toRealPath().equals(root.toRealPath())) return repo;
        repo.close();
        throw new IOException("Не удалось определить рабочее дерево проекта.");
    }

    private static void check(IProgressMonitor monitor) throws InterruptedException {
        if (monitor != null && monitor.isCanceled()) throw new InterruptedException("Анализ отменён.");
    }

    static List<String> branches(Path root) throws IOException {
        try (Repository repo = open(root)) {
            return repo.getRefDatabase().getRefsByPrefix(Constants.R_HEADS).stream()
                    .filter(r -> !r.isSymbolic()).map(r -> r.getName().substring(Constants.R_HEADS.length()))
                    .sorted().toList();
        }
    }

    static String current(Path root) throws IOException {
        try (Repository repo = open(root)) {
            String ref = repo.getFullBranch();
            return ref != null && ref.startsWith(Constants.R_HEADS) ? ref.substring(Constants.R_HEADS.length()) : "";
        }
    }

    static String commit(Path root, String branch) throws IOException {
        try (Repository repo = open(root)) {
            String name = branch.equals(Constants.HEAD) || branch.startsWith(Constants.R_HEADS)
                    ? branch : Constants.R_HEADS + branch;
            Ref ref = repo.exactRef(name);
            if (ref == null || ref.getObjectId() == null) throw new IOException("Нет локальной ветки " + branch);
            return ref.getObjectId().name();
        }
    }

    private static String common(Repository repo, String left, String right) throws IOException {
        try (RevWalk walk = new RevWalk(repo)) {
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(walk.parseCommit(ObjectId.fromString(left)));
            walk.markStart(walk.parseCommit(ObjectId.fromString(right)));
            RevCommit base = walk.next();
            if (base == null || walk.next()!=null) throw new IOException("Нет однозначного общего предка веток.");
            return base.name();
        }
    }

    static String taskBase(Path root, String dev, String tip, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        check(monitor);
        String head = commit(root,dev);
        try (Repository repo = open(root); RevWalk walk = new RevWalk(repo)) {
            String base = common(repo,head,tip);
            if (!base.equals(tip)) return base;
            walk.setFirstParent(true);
            walk.setRetainBody(false);
            walk.markStart(walk.parseCommit(ObjectId.fromString(head)));
            for (RevCommit c; (c=walk.next())!=null;) {
                check(monitor);
                if (c.name().equals(tip)) break;
                if (c.getParentCount()!=2 || !c.getParent(1).name().equals(tip)) continue;
                String fork = common(repo,c.getParent(0).name(),tip);
                if (!fork.equals(tip)) return fork;
            }
        }
        throw new IOException("Задача уже входит в " + dev + ". Не удалось восстановить её границы.");
    }

    static Set<String> dirty(Path root) throws IOException {
        try (Repository repo = open(root)) {
            var status = Git.wrap(repo).status().call();
            Set<String> result = new HashSet<>(status.getUncommittedChanges());
            result.addAll(status.getUntracked());
            return result;
        } catch (GitAPIException ex) { throw new IOException("Ошибка проверки рабочего дерева",ex); }
    }

    static void checkout(Path root, String name, boolean create, String expected) throws IOException {
        if (!Repository.isValidRefName(Constants.R_HEADS+name) || !name.startsWith("ext"))
            throw new IOException("Недопустимая ветка расширения.");
        try (Repository repo = open(root)) {
            if (repo.getRepositoryState()!=RepositoryState.SAFE || !dirty(root).isEmpty()
                    || !expected.equals(commit(root,Constants.HEAD)))
                throw new IOException("Рабочее дерево или HEAD изменились. Обновите план.");
            if ((repo.exactRef(Constants.R_HEADS+name)!=null)==create)
                throw new IOException("Список веток изменился. Обновите план.");
            var cmd = Git.wrap(repo).checkout().setName(name).setCreateBranch(create);
            if (create) cmd.setStartPoint(expected);
            cmd.call();
            if (!name.equals(current(root))) throw new IOException("Не удалось открыть ветку " + name);
        } catch (GitAPIException ex) { throw new IOException("Ошибка переключения ветки. "+ex.getMessage(),ex); }
    }

    static void returnTo(Path root,String branch,String expectedCommit,String currentName,String head) throws IOException {
        try (Repository repo=open(root)) {
            if (!current(root).equals(currentName) || !currentName.startsWith("ext")
                    || !commit(root,"HEAD").equals(head) || repo.getRepositoryState()!=RepositoryState.SAFE
                    || !dirty(root).isEmpty() || repo.exactRef(Constants.R_HEADS+branch)==null
                    || !commit(root,branch).equals(expectedCommit))
                throw new IOException("Ветки или рабочее дерево изменились. Возврат на исходную ветку отменён.");
            Git.wrap(repo).checkout().setName(branch).call();
        } catch(GitAPIException ex) {throw new IOException("Ошибка возврата на исходную ветку",ex);}
    }

    record FileChange(String status, String path, String diff) {}

    static List<FileChange> changes(Path root, String base, String tip, String prefix, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        check(monitor);
        try (Repository repo=open(root); RevWalk walk=new RevWalk(repo);
                var out=new ByteArrayOutputStream(); var format=new DiffFormatter(out)) {
            format.setRepository(repo);
            format.setQuotePaths(false);
            format.setContext(5);
            format.setDetectRenames(false);
            if (!prefix.isBlank()) format.setPathFilter(PathFilter.create(prefix));
            var entries=format.scan(walk.parseCommit(ObjectId.fromString(base)).getTree(),
                    walk.parseCommit(ObjectId.fromString(tip)).getTree());
            if (entries.size()>250) throw new IOException("В сравнении "+entries.size()
                    +" файлов. Проверьте ветку задачи и базу сравнения.");
            format.setDetectRenames(true);
            var rename=format.getRenameDetector();
            rename.addAll(entries);
            List<FileChange> result=new ArrayList<>();
            for (var entry : rename.compute()) {
                check(monitor);
                String path=entry.getChangeType()==DiffEntry.ChangeType.DELETE ? entry.getOldPath() : entry.getNewPath();
                String patch="Этот тип файла требует ручной проверки.";
                if (path.endsWith(".bsl") || path.endsWith(".mdo") || path.endsWith(".form") || RightsReview.role(path)) {
                    out.reset();
                    format.format(entry);
                    patch=out.toString(StandardCharsets.UTF_8);
                    if (patch.length()>40000) patch=patch.substring(0,40000)+"\n… diff обрезан для отображения …";
                }
                result.add(new FileChange(entry.getChangeType().name().substring(0,1),path,patch));
            }
            return result;
        }
    }

    static String read(Path root, String commit, String path, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        String result=readOptional(root,commit,path,monitor);
        if (result==null) throw new IOException("В выбранной версии отсутствует "+path);
        return result;
    }

    static String readOptional(Path root, String commit, String path, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        check(monitor);
        try (Repository repo=open(root); RevWalk walk=new RevWalk(repo);
                TreeWalk file=TreeWalk.forPath(repo,path,walk.parseCommit(ObjectId.fromString(commit)).getTree())) {
            if (file==null) return null;
            return new String(repo.open(file.getObjectId(0),Constants.OBJ_BLOB).getBytes(),StandardCharsets.UTF_8);
        }
    }

    static String merge(String target, String base, String source, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        check(monitor);
        var merged=new MergeAlgorithm().merge(RawTextComparator.DEFAULT,
                raw(base),raw(target),raw(source));
        check(monitor);
        if (merged.containsConflicts()) return null;
        var out=new ByteArrayOutputStream();
        new MergeFormatter().formatMerge(out,merged,List.of("base","target","source"),StandardCharsets.UTF_8);
        return out.toString(StandardCharsets.UTF_8);
    }

    record Overlap(int releaseLine,int taskLine,String release,String task,String ancestor) {}
    record Conflicts(List<String> fixed,List<Overlap> blocks) {
        String resolve(List<String> choices) throws IOException {
            if(choices.size()!=blocks.size() || fixed.size()!=blocks.size()+1)
                throw new IOException("Согласуйте все пересечения.");
            StringBuilder result=new StringBuilder(fixed.get(0));
            for(int i=0;i<choices.size();i++) {
                String choice=choices.get(i);
                if(choice==null || choice.lines().anyMatch(l->l.stripLeading().matches("(<<<<<<<|=======|>>>>>>>|[|]{7}).*")))
                    throw new IOException("Проверьте решение для участка "+(i+1));
                choice=choice.replace("\r\n","\n").replace('\r','\n');
                result.append(choice);
                if(!choice.isEmpty() && !choice.endsWith("\n") && !fixed.get(i+1).isEmpty()) result.append('\n');
                result.append(fixed.get(i+1));
            }
            return result.toString();
        }
    }

    static Conflicts conflicts(String target,String base,String source) throws IOException {
        var texts=List.of(raw(base),raw(target),raw(source));
        var merged=new MergeAlgorithm().merge(RawTextComparator.DEFAULT,texts.get(0),texts.get(1),texts.get(2));
        var fixed=new ArrayList<String>();
        var overlaps=new ArrayList<Overlap>();
        StringBuilder plain=new StringBuilder();
        String left=null,ancestor="";
        int line=0;
        for(var chunk:merged) {
            int seq=chunk.getSequenceIndex(),begin=chunk.getBegin(),end=chunk.getEnd();
            var text=texts.get(seq);
            String fragment=begin==end?"":text.getString(begin,end,false);
            switch(chunk.getConflictState()) {
                case NO_CONFLICT -> plain.append(fragment);
                case FIRST_CONFLICTING_RANGE -> {
                    if(seq!=1 || left!=null) throw new IOException("Не удалось выделить участок релиза.");
                    fixed.add(plain.toString());plain.setLength(0);
                    left=fragment;line=begin+1;
                }
                case BASE_CONFLICTING_RANGE -> ancestor=fragment;
                case NEXT_CONFLICTING_RANGE -> {
                    if(seq!=2 || left==null) throw new IOException("Не удалось выделить участок задачи.");
                    overlaps.add(new Overlap(line,begin+1,left,fragment,ancestor));left=null;ancestor="";
                }
                default -> throw new IOException("Неизвестный вид пересечения.");
            }
        }
        if(left!=null || overlaps.isEmpty()) throw new IOException("Обновите план переноса.");
        fixed.add(plain.toString());
        return new Conflicts(List.copyOf(fixed),List.copyOf(overlaps));
    }

    private static RawText raw(String value) {
        return new RawText(value.replace("\r\n","\n").getBytes(StandardCharsets.UTF_8));
    }
}
