package ru.cicd.edt.extensionmigrator;

import java.nio.file.*;
import java.util.*;
import org.eclipse.jgit.api.Git;

public class LocalGitTest {
    static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("edt-local-git");
        String branch="ext345/AFLT-1_Проверка";
        try (Git git=Git.init().setDirectory(root.toFile()).setInitialBranch("dev").call()) {
            Path module=Files.createDirectories(root.resolve("проект/src")).resolve("Модуль.bsl");
            Files.writeString(module,"А\nБ\nВ\nГ\n");
            git.add().addFilepattern(".").call();
            String base=git.commit().setAuthor("Test","test@example.org").setCommitter("Test","test@example.org").setMessage("base").call().name();
            LocalGit.checkout(root,branch,true,base);
            check(LocalGit.current(root).equals(branch));
            Files.writeString(module,"А\nБ\nВ\nД\n");
            check(!LocalGit.dirty(root).isEmpty());
            try { LocalGit.checkout(root,"ext345/AFLT-2",true,base); throw new AssertionError(); }
            catch(java.io.IOException expected) { }
            git.add().addFilepattern(".").call();
            String tip=git.commit().setAuthor("Test","test@example.org").setCommitter("Test","test@example.org").setMessage("feature").call().name();
            var files=LocalGit.changes(root,base,tip,"проект",null);
            check(files.size()==1 && files.get(0).diff().contains("+Д"));
            check(LocalGit.read(root,tip,files.get(0).path(),null).equals(Files.readString(module)));
            check(LocalGit.taskBase(root,"dev",tip,null).equals(base));
            LocalGit.checkout(root,branch+"-2",true,tip);
            LocalGit.checkout(root,branch,false,tip);
            check(LocalGit.branches(root).size()==3);
            try { LocalGit.returnTo(root,"dev",tip,branch,tip); throw new AssertionError(); }
            catch(java.io.IOException expected) { }
            LocalGit.returnTo(root,"dev",base,branch,tip);
            check(LocalGit.current(root).equals("dev") && LocalGit.commit(root,branch).equals(tip));
            LocalGit.checkout(root,branch,false,base);
            check(LocalGit.merge("1\nБ\nВ\nГ\n","А\nБ\nВ\nГ\n","А\nБ\nВ\nД\n",null).equals("1\nБ\nВ\nД\n"));
            check(LocalGit.merge("1\n","2\n","3\n",null)==null);
            var blocks=LocalGit.conflicts("Р\r\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nИ\n","А\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nИ\n","Т\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nЯ\n");
            check(blocks.blocks().size()==1 && blocks.blocks().get(0).release().equals("Р\n"));
            check(blocks.resolve(java.util.List.of("Выбор")).equals("Выбор\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nЯ\n"));
            var pair=LocalGit.conflicts("Р\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nР","А\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nИ","Т\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nТ");
            check(pair.blocks().size()==2 && pair.resolve(java.util.List.of("Т","Р")).equals("Т\nБ\nВ\nГ\nД\nЕ\nЖ\nЗ\nР"));
            try { pair.resolve(java.util.List.of("<<<<<<<","Р"));throw new AssertionError(); } catch(java.io.IOException expected) {}
        } finally {
            try (var files=Files.walk(root)) {
                for (Path path:files.sorted(Comparator.reverseOrder()).toList()) {
                    path.toFile().setWritable(true);
                    Files.delete(path);
                }
            }
        }
        if (args.length==4) {
            Path repo=Path.of(args[0]);
            String tip=LocalGit.commit(repo,args[2]);
            String base=LocalGit.taskBase(repo,args[1],tip,null);
            var changes=LocalGit.changes(repo,base,tip,args[3],null);
            for (var c:changes) System.out.println(c.status()+" "+c.path()+" "+c.diff().length());
            check(changes.size()==2);
        }
        System.out.println("LocalGitTest OK");
    }
}
