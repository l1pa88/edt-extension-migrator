package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.*;
import org.eclipse.core.resources.*;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.IFileEditorInput;
import static ru.cicd.edt.extensionmigrator.AnalyzeBranchChangesHandler.*;
import ru.cicd.edt.extensionmigrator.TransferPlan.Item;

/** One analyzed revision and its drafts. Only apply and undo mutate workspace resources. */
final class TransferSession extends AnalyzeBranchChangesHandler.MigrationEngine {
    record Input(IProject project,IProject extension,Path root,Branch current,String source,String dev) {}
    record Event(String status,String name,String message,Object marker) {}
    static final class Draft {
        final Change change;
        final List<Item> selection;
        final String key;
        String original="",release="",result="",problem="",conflict="",hash;
        List<MetadataReview.Row> metadata=List.of();
        TaskUpdate.Draft history;
        LocalGit.Conflicts overlap;
        List<String> answers=List.of();
        boolean resolved,partial,shared;
        boolean reviewed;
        List<Item> warnings() {return selection.stream().filter(i->i.status==TransferPlan.Status.REVIEW).toList();}
        Draft(Change change,List<Item> items) {
            this.change=change; selection=List.copyOf(items);key=TransferPlan.signature(items);
        }
        String title() {
            return String.join(" / ",TransferPlan.parents(change.path()))+" / "+TransferPlan.module(change.path());
        }
    }
    final TransferPlan plan;
    final TransferUndo undo;
    final Map<String,Draft> cache=new HashMap<>();
    final List<Event> events=new ArrayList<>();
    final String prefix;
    final boolean existing;
    final String branchHead;
    final Set<String> finished=new LinkedHashSet<>();
    List<Draft> drafts=List.of();
    List<Change> missing=List.of();
    final Map<String,String> decisions=new LinkedHashMap<>();
    private String ancestor;
    private Input input;
    boolean switched;
    String activeHead;

    static TransferSession analyze(Input in,IProgressMonitor monitor) throws Exception {
        return analyze(in,monitor,Map.of());
    }

    private static TransferSession analyze(Input in,IProgressMonitor monitor,Map<String,String> decisions) throws Exception {
        monitor.beginTask("Анализ изменений",1000);
        if (!in.current.ref().equals(LocalGit.current(in.root))) throw new IOException("Изменилась текущая ветка.");
        if (!in.project.getName().equals(readBaseProject(in.extension))
                || !findGitRoot(in.extension.getLocation().toFile().toPath()).equals(in.root))
            throw new IOException("Выберите расширение основного проекта из того же рабочего дерева.");
        String head=LocalGit.commit(in.root,"HEAD"), tip=LocalGit.commit(in.root,in.source);
        String fork=taskBase(in.root,in.dev,tip,monitor);
        String prefix=in.root.relativize(in.project.getLocation().toFile().toPath()).toString().replace('\\','/');
        var changes=readChanges(in.root,fork,tip,head,prefix,monitor,decisions);
        if (monitor.isCanceled()) throw new InterruptedException();
        if (changes.isEmpty()) throw new IOException("В выбранной ветке нет изменений основного проекта относительно предка.");
        var enriched=enrichWithModels(in.project,in.extension,prefix,changes,monitor);
        if (monitor.isCanceled()) throw new InterruptedException();
        var result=new TransferSession(in,head,tip,prefix,in.dev.replace("refs/heads/","")+" · "+fork.substring(0,10),enriched);
        result.ancestor=fork;result.input=in;result.decisions.putAll(decisions);
        return result;
    }

    LocalGit.Conflicts overlaps(String path,IProgressMonitor m) throws Exception {
        return LocalGit.conflicts(LocalGit.read(gitRoot,targetCommit,path,m),LocalGit.read(gitRoot,ancestor,path,m),
                LocalGit.read(gitRoot,sourceCommit,path,m));
    }

    TransferSession resolve(String path,String text,IProgressMonitor m) throws Exception {
        var choices=new LinkedHashMap<>(decisions);
        choices.put(path,text);
        var next=analyze(input,m,choices);
        if(!next.targetCommit.equals(targetCommit)||!next.sourceCommit.equals(sourceCommit)||!next.ancestor.equals(ancestor))
            throw new IOException("Ветки изменились. Обновите план на первом шаге.");
        var file=next.plan.files.get(path);
        if(file==null || file.methodAnalysis().startsWith("AST-анализ BSL недоступен"))
            throw new IOException(file==null?"Файл исчез из плана.":file.methodAnalysis());
        for(var item:next.plan.items) if(!item.file.path().equals(path))
            for(var old:plan.items) if(item.key().equals(old.key()) && item.options.contains(old.choice)) {
                item.checked=old.checked;item.choice=old.choice;break;
            }
        cache.forEach((key,draft)->{if(!draft.change.path().equals(path) && draft.selection.stream().allMatch(old->
                next.plan.items.stream().anyMatch(i->i.key().equals(old.key()) && i.status==old.status && i.reason.equals(old.reason))))
                next.cache.put(key,draft);});
        return next;
    }

    TransferSession(Input in,String head,String tip,String prefix,String label,List<Change> changes) throws Exception {
        super(in.root,in.current,head,label,in.source,tip,extensionBranchName(in.current.ref(),in.source),
                in.project,in.extension,changes);
        this.prefix=prefix.isBlank()?"":prefix+"/";
        existing=extensionBranch!=null && LocalGit.branches(gitRoot).contains(extensionBranch);
        branchHead=existing?LocalGit.commit(gitRoot,extensionBranch):head;
        activeHead=head;
        plan=new TransferPlan(this);
        undo=new TransferUndo(extensionProject);
    }

    boolean reopen() {return existing && !branchHead.equals(targetCommit);}
    boolean canUndo() {return switched || !undo.journal.isEmpty() || !undo.histories.isEmpty();}
    String action() {
        if (extensionBranch==null) return "Недоступно. Нужна ветка release/… или соответствующая ветка расширения и feature/AFLT-…";
        return (extensionBranch.equals(target.ref())?"Текущая ветка ":existing?"Открыть ветку ":"Создать ветку ")+extensionBranch;
    }

    private IFile file(Change change) throws IOException {
        if (!change.path().startsWith(prefix)) throw new IOException("Файл вне основного проекта.");
        String relative=change.path().substring(prefix.length());
        if (!relative.startsWith("src/") || relative.contains("..") || relative.contains("\\"))
            throw new IOException("Недопустимый путь "+relative);
        IFile file=extensionProject.getFile(relative);
        if (file.isLinked(IResource.CHECK_ANCESTORS) || file.getLocation()==null
                || !file.getLocation().toFile().toPath().normalize().startsWith(extensionProject.getLocation().toFile().toPath()))
            throw new IOException("Недопустимое расположение файла расширения.");
        return file;
    }
    static String contents(IFile file) throws Exception {
        byte[] raw=TransferUndo.read(file);
        return raw==null?"":new String(raw,Charset.forName(file.getCharset())).replaceFirst("^\ufeff","");
    }

    void prepare(IProgressMonitor monitor) throws Exception {
        var order=plan.order();
        var result=new ArrayList<Draft>();
        var needed=new LinkedHashMap<UUID,Change>();
        monitor.beginTask("Формирование черновиков",order.size());
        for(String path:order) {
            if(monitor.isCanceled()) throw new InterruptedException();
            Change c=plan.files.get(path);
            if (isAdoptableMissing(c)) needed.put(c.modelUuid(),c);
            if (c.properties()!=null) for (String type:c.properties().links().references().keySet()) {
                var linked=plan.files.get(prefix+MetadataLinks.path(type));
                if (linked!=null && isAdoptableMissing(linked)) needed.put(linked.modelUuid(),linked);
            }
            var selected=plan.selected(path);
            String key=TransferPlan.signature(selected);
            Draft d=cache.get(key);
            if (d==null) {
                d=new Draft(c,selected);
                try { generate(d,monitor); cache.put(key,d); }
                catch(InterruptedException ex) {throw ex;}
                catch(Exception ex) {d.problem=describeFailure(ex);}
            }
            result.add(d);
            monitor.worked(1);
        }
        drafts=List.copyOf(result);
        missing=List.copyOf(needed.values());
    }

    private void generate(Draft d,IProgressMonitor monitor) throws Exception {
        var c=d.change;
        var dest=file(c);
        d.hash=fileHash(dest);
        d.original=contents(dest);
        d.release=LocalGit.read(gitRoot,targetCommit,c.path(),monitor);
        if (c.properties()!=null) {
            d.metadata=MetadataReview.build(c.properties(),d.original,handlerPrefix);
            d.result=c.properties().description(handlerPrefix);
            if(!d.original.isBlank()) MetadataReview.verifyTarget(c.properties(),d.original);
            if (!c.properties().links().bindings().isEmpty())
                d.result+="\nПри необходимости основной реквизит будет заимствован в Form.form и BaseForm/Form.form.";
            return;
        }
        var methods=d.selection.stream().map(i->i.method).toList();
        var choices=new LinkedHashMap<String,String>();
        for(var item:d.selection) choices.put(item.label(),item.choice);
        var parts=renderParts(methods,c.guards(),handlerPrefix,taskMarker(),choices);
        if (parts.size()!=methods.size()) throw new IOException("Не удалось сформировать все выбранные методы.");
        String form=c.path().substring(0,c.path().lastIndexOf('/')+1)+"Form.form";
        var layout=plan.files.get(form);
        var properties=layout==null?null:layout.properties();
        Path state=Activator.getDefault().getStateLocation().toFile().toPath();
        Path history=TaskUpdate.location(state,dest.getLocationURI()+"|"+extensionBranch+"|"+taskMarker());
        d.partial=methods.size()!=c.changedMethods().size() && d.original.lines().anyMatch(line->
                line.strip().matches("(?i)//\\h*"+java.util.regex.Pattern.quote(taskMarker())));
        try {d.history=TaskUpdate.prepare(history,d.original,taskMarker(),parts,properties,false,d.partial);}
        catch(IOException ex) {
            try { d.history=TaskUpdate.prepare(history,d.original,taskMarker(),parts,properties,true,d.partial); }
            catch(IOException blocked) {throw ex;}
            d.overlap=LocalGit.conflicts(d.original,d.history.prior().generated(),d.history.state().generated());
            d.answers=Collections.nCopies(d.overlap.blocks().size(),null);
            d.conflict="Нажмите «Согласовать пересечения…», чтобы объединить задачу с текущим модулем.";
        }
        if(d.history.review()!=null) {
            d.partial=true;
            d.overlap=d.history.review();
            d.answers=Collections.nCopies(d.overlap.blocks().size(),null);
            d.conflict="Нет локальной истории. Нажмите «Согласовать пересечения…» и сравните вставки задачи с текущим кодом.";
        }
        d.result=d.history.preview();
        d.shared=ControlledMerge.sharedInsertion(d.result,taskMarker());
    }

    void validate(Draft d) throws Exception {
        if (!d.problem.isEmpty()) throw new IOException(d.problem);
        if(d.history==null) return;
        if(d.overlap!=null && !d.resolved)throw new IOException("Сначала согласуйте пересечения.");
        String text=d.result.replace("\r\n","\n").replace('\r','\n');
        if(d.overlap!=null && text.equals(d.original.replace("\r\n","\n").replace('\r','\n')))
            throw new IOException("Оставлен текущий код. Исключите файл из переноса или измените решение.");
        ControlledMerge.protect(d.history.preview(),text,taskMarker());
        ControlledMerge.protectColleagues(d.original,text,taskMarker());
        if(d.partial) {
            var names=d.selection.stream().map(Item::label).toList();
            if(!ControlledMerge.outsideSelected(d.history.preview(),names).equals(ControlledMerge.outsideSelected(text,names)))
                throw new IOException("В черновике изменён невыбранный метод.");
        }
        if (!controlledBase(text).equals(controlledBase(d.history.preview())) || !structure(text).equals(structure(d.history.preview())))
            throw new IOException("Изменены сигнатуры, директивы или контролируемый исходный код.");
        if(text.lines().anyMatch(l->l.matches("^(<<<<<<<|=======|>>>>>>>).*")))
            throw new IOException("Остались метки конфликта.");
        BslMethodAnalyzer.validateDraft(text,taskMarker());
    }

    private void editors() throws IOException {
        boolean[] dirty={false};
        Display.getDefault().syncExec(()->{
            for(var window:PlatformUI.getWorkbench().getWorkbenchWindows()) for(var page:window.getPages())
            for(var editor:page.getDirtyEditors()) {
                if (editor.getEditorInput() instanceof IFileEditorInput input) {
                    var p=input.getFile().getProject();
                    if (p.equals(baseProject)||p.equals(extensionProject)) dirty[0]=true;
                }
            }
        });
        if(dirty[0]) throw new IOException("Сохраните открытые изменения основного проекта и расширения в EDT.");
    }

    private void check(String branch,String head) throws Exception {
        if(!branch.equals(LocalGit.current(gitRoot)) || !head.equals(LocalGit.commit(gitRoot,"HEAD"))
                || !sourceCommit.equals(LocalGit.commit(gitRoot,source))) throw new IOException("Ветка или коммит изменились. Повторите анализ.");
        if(hasDirtyBaseFiles()) throw new IOException("В основной конфигурации есть незакоммиченные правки.");
        editors();
    }

    private void refresh(IProgressMonitor monitor) throws Exception {
        baseProject.refreshLocal(IResource.DEPTH_INFINITE,monitor);
        extensionProject.refreshLocal(IResource.DEPTH_INFINITE,monitor);
        Job.getJobManager().join(ResourcesPlugin.FAMILY_AUTO_BUILD,monitor);
    }

    void openBranch(IProgressMonitor monitor) throws Exception {
        check(target.ref(),targetCommit);
        if (extensionBranch==null) throw new IOException(action());
        if (extensionBranch.equals(target.ref())) return;
        if(existing && !branchHead.equals(LocalGit.commit(gitRoot,extensionBranch))) throw new IOException("Целевая ветка обновилась.");
        LocalGit.checkout(gitRoot,extensionBranch,!existing,targetCommit);
        switched=true;
        activeHead=branchHead;
        refresh(monitor);
        check(extensionBranch,activeHead);
        events.add(new Event("Ветка",extensionBranch,existing?"Открыта":"Создана от "+target.ref(),null));
    }

    private void verifyMetadata(IProgressMonitor monitor) throws Exception {
        Map<String,String> proposed=new HashMap<>();
        MetadataLinks.Files files=path->{
            if(proposed.containsKey(path))return proposed.get(path);
            if(!path.startsWith("src/") || path.contains("..") || path.contains("\\"))
                throw new IOException("Недопустимый путь зависимости "+path);
            var file=extensionProject.getFile(path);
            if(!file.exists() || file.isLinked(IResource.CHECK_ANCESTORS) || !file.isSynchronized(IResource.DEPTH_ZERO))
                throw new IOException("Проверьте доступность и синхронизацию "+path+" в EDT.");
            return contents(file);
        };
        for(var draft:drafts) {
            if(monitor.isCanceled())throw new InterruptedException();
            String path=draft.change.path().substring(prefix.length());
            var plan=draft.change.properties();
            if(plan==null) {proposed.put(path,draft.result);continue;}
            monitor.subTask("Проверка структуры и связей · "+draft.title());
            try {
                var preview=MetadataReview.project(plan,path,files,handlerPrefix);
                proposed.put(path,preview.form());
                if(preview.paired())proposed.put(preview.snapshotPath(),preview.snapshot());
            } catch(InterruptedException ex) {throw ex;}
            catch(Exception ex) {throw new IOException(draft.title()+" — "+ex.getMessage(),ex);}
        }
    }

    void apply(IProgressMonitor monitor) {
        monitor.beginTask("Применение плана",IProgressMonitor.UNKNOWN);
        String stage="Предварительная проверка";
        try {
            if (reopen()) throw new IOException("Сначала откройте ветку и обновите план.");
            for(var draft:drafts) {
                if(!draft.reviewed) throw new IOException("Не согласован файл "+draft.title());
                validate(draft);
                if(!draft.hash.equals(fileHash(file(draft.change)))) throw new IOException("Изменился файл "+draft.title());
            }
            if(missing.isEmpty())verifyMetadata(monitor);
            openBranch(monitor);
            Set<String> before=errors();
            if(!missing.isEmpty()) {
                stage="Заимствование";
                monitor.subTask(stage);
                if(!LocalGit.dirty(gitRoot).isEmpty()) throw new IOException("Перед заимствованием требуется чистое рабочее дерево.");
                var baseline=undo.snapshot();
                try {
                    borrowObjects(extensionProject,missing,monitor);
                    refresh(monitor);
                    String report=checkBuild(before,monitor);
                    if(!report.isBlank()) throw new IOException(report);
                } finally {undo.adopted(baseline);}
                for(Change c:missing) events.add(new Event("Заимствовано",String.join(" / ",TransferPlan.parents(c.path())),c.kind(),null));
                stage="Проверка структуры после заимствования";
                verifyMetadata(monitor);
            }
            var actual=new LinkedHashMap<String,Change>();
            for(var c:enrichWithModels(baseProject,extensionProject,prefix.isEmpty()?"":prefix.substring(0,prefix.length()-1),
                    changes,monitor)) actual.put(c.path(),c);
            for (var draft:drafts) {
                stage=draft.title();
                monitor.subTask(stage);
                var c=actual.get(draft.change.path());
                if (c==null || !Objects.equals(c.modelUuid(),draft.change.modelUuid()) || !c.modelState().contains("найден в расширении:")
                        || c.modelState().contains("недоступен для расширения"))
                    throw new IOException("EDT не подтвердила заимствование и доступность объекта.");
                write(c,draft,monitor);
                finished.add(c.path());
                if(!draft.conflict.isBlank()) events.add(new Event("Разрешено",stage,"Применено согласованное решение конфликта.",null));
                for(var item:draft.selection) events.add(new Event("Перенесено",item.name(),item.choice,null));
            }
        } catch(Exception ex) {
            events.add(new Event("Конфликт",stage,describeFailure(ex),null));
        }
        for(var c:plan.declined) events.add(new Event("Пропущено",c.path(),c.methodAnalysis(),null));
        for(var c:plan.included) events.add(new Event("Уже в релизе",c.path(),c.methodAnalysis(),null));
        for(var item:plan.items) if(!item.checked||!finished.contains(item.file.path())) {
            boolean conflict=item.status==TransferPlan.Status.CONFLICT;
            events.add(new Event(conflict?"Конфликт":item.status==TransferPlan.Status.BLOCKED?"Перенос невозможен":"Пропущено",item.name(),item.checked?"Операция остановлена":
                    item.options.isEmpty()?TransferPlan.guidance(item):"Не выбрано",null));
        }
        try {
            String report=checkBuild(Set.of(),monitor);
            int count=0;
            for(var m:extensionProject.findMarkers(IMarker.PROBLEM,true,IResource.DEPTH_INFINITE))
                if (m.getAttribute(IMarker.SEVERITY,-1)==IMarker.SEVERITY_ERROR) {
                    count++;
                    events.add(new Event("Ошибка EDT",m.getResource().getProjectRelativePath()+" · "+m.getAttribute(IMarker.LINE_NUMBER,0),
                            m.getAttribute(IMarker.MESSAGE,""),m));
                }
            List<ModelIssues.Problem> problems=new ArrayList<>();
            boolean known=ModelIssues.collect(extensionProject,new LinkedHashSet<>(),problems);
            for (var problem:problems)
                events.add(new Event("Ошибка EDT",problem.name(),problem.message(),problem));
            if (!known || !report.isBlank() && (count+problems.size()==0 || report.startsWith("Проверка")))
                events.add(new Event("Диагностика",extensionProject.getName(),report.isBlank()?MODEL_UNKNOWN:report,null));
            else if(count==0 && problems.isEmpty()) events.add(new Event("Проверено",extensionProject.getName(),"EDT не сообщила об ошибках. Проверьте применимость в базе.",null));
        } catch(Exception ex) {events.add(new Event("Диагностика","Проверка не завершена",describeFailure(ex),null));}
    }

    private void write(Change c,Draft draft,IProgressMonitor monitor) throws Exception {
        check(extensionBranch,activeHead);
        IFile dest=targetModuleFile(c);
        if (dest==null || !dest.equals(file(c))) throw new IOException("Файл недоступен или не соответствует UUID.");
        String old=contents(dest);
        String hash=fileHash(dest);
        boolean justAdopted=missing.stream().anyMatch(m->m.modelUuid().equals(c.modelUuid()));
        if(!hash.equals(draft.hash) && !(justAdopted && draft.hash.equals("MISSING") && (old.isBlank()||c.properties()!=null)))
            throw new IOException("Файл изменился после согласования.");
        byte[] prior=TransferUndo.read(dest);
        Charset charset=Charset.forName(dest.exists()?dest.getCharset():extensionProject.getDefaultCharset());
        FormPair pair=null;
        String updated;
        if(c.properties()!=null) {
            var linked=new LinkedFiles(c,dest);
            var projection=FormAdoption.prepare(c.properties(),old,linked.text,handlerPrefix,linked);
            updated=projection.form();
            if(projection.paired()) pair=new FormPair(FormPair.Revision.capture(dest,old,updated),
                    FormPair.Revision.capture(extensionProject.getFile(projection.snapshotPath()),
                            linked.read(projection.snapshotPath()),projection.snapshot()));
            linked.verify();
        } else {
            if(!old.equals(draft.original)) throw new IOException("Содержимое модуля изменилось.");
            for(var item:draft.selection) {
                var check=assess(c,item.method);
                if(check.verdict()==Verdict.BLOCKED || check.verdict()==Verdict.REVIEW && item.status!=TransferPlan.Status.REVIEW)
                    throw new IOException(item.label()+" — "+check.reason()+" Повторите анализ.");
            }
            validate(draft);
            updated=draft.result.replace("\r\n","\n").replace('\r','\n').replace("\n",old.contains("\r\n")?"\r\n":"\n");
        }
        if(!hash.equals(fileHash(dest))) throw new IOException("Файл изменился во время проверки.");
        if(pair!=null) {
            pair.commit(false,monitor);
            undo.record(pair.base().file(),pair.base().before(),pair.base().after());
        } else writeModuleContents(dest,old,updated,charset,monitor);
        undo.record(dest,prior,TransferUndo.read(dest));
        if(!contents(dest).equals(updated)) throw new IOException("Текст после записи отличается от согласованного.");
        if(draft.history!=null && draft.history.review()==null) {draft.history.remember(); undo.histories.add(draft.history);}
    }

    void rollback(IProgressMonitor monitor) throws Exception {
        editors();
        if(!extensionBranch.equals(LocalGit.current(gitRoot)) || !activeHead.equals(LocalGit.commit(gitRoot,"HEAD")))
            throw new IOException("Ветка или коммит изменились. Откат отменён.");
        undo.restore(monitor);
        if(switched) {
            LocalGit.returnTo(gitRoot,target.ref(),targetCommit,extensionBranch,activeHead);
            switched=false;
        }
        refresh(monitor);
        events.add(new Event("Откат","Изменения восстановлены","Ветка "+target.ref()+". Созданная ветка не удаляется.",null));
    }
}
