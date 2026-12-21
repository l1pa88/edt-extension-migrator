package ru.cicd.edt.extensionmigrator;

import java.lang.reflect.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.file.Files;
import org.eclipse.core.resources.*;
import org.eclipse.swt.widgets.*;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.jgit.api.Git;
import static ru.cicd.edt.extensionmigrator.AnalyzeBranchChangesHandler.*;
import static ru.cicd.edt.extensionmigrator.TransferTest.check;

/** Run on an interactive Windows workstation using the target JFace/SWT bundles. No running workbench needed. */
public class WizardSmokeTest {
    private static Object field(Object o,String name,Object... set) throws Exception {
        Field f=o.getClass().getDeclaredField(name);f.setAccessible(true);
        if (set.length>0) f.set(o,set[0]);
        return f.get(o);
    }
    private static void invoke(Object o,String name,int... args) throws Exception {
        Method method=o.getClass().getDeclaredMethod(name,args.length==0?new Class<?>[0]:new Class<?>[]{int.class});
        method.setAccessible(true);
        if(args.length==0)method.invoke(o);else method.invoke(o,args[0]);
    }
    private static IProject project() {
        var file=(IFile)Proxy.newProxyInstance(IFile.class.getClassLoader(),new Class<?>[]{IFile.class},
                (obj,m,args)->new java.io.ByteArrayInputStream("<Configuration><namePrefix>Расш_</namePrefix></Configuration>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return (IProject)Proxy.newProxyInstance(IProject.class.getClassLoader(),new Class<?>[]{IProject.class},
                (obj,m,args)->m.getName().equals("getFile")?file:"Проект");
    }

    public static void main(String[] args) throws Exception {
        Display display=new Display();
        Shell parent=new Shell(display);
        var root=Files.createTempDirectory("wizard-test");
        try (Git git=Git.init().setDirectory(root.toFile()).call()) {
            var wizard=new TransferWizard(parent,null);
            wizard.create();
            var overlaps=LocalGit.conflicts("Релиз\n","Предок\n","Задача\n");
            check(overlaps.blocks().get(0).ancestor().equals("Предок\n"));
            var dialog=wizard.new FragmentDialog(parent,overlaps,0,null);
            dialog.create();
            check(((StyledText)field(dialog,"editor")).getText().strip().equals("Релиз"));
            dialog.close();
            var project=project();
            var input=new TransferSession.Input(project,project,root,new Branch("release/1.0.6.345","release/1.0.6.345"),
                    "feature/AFLT-2_Тест","dev");
            var methods=BslMethodAnalyzer.compareLexically("","Процедура Первая()\n А = 1;\nКонецПроцедуры\n\nПроцедура Вторая()\n Б = 2;\nКонецПроцедуры");
            var c=new Change("M","project/src/Documents/Документ/ObjectModule.bsl","Модуль",
                    "найден в расширении: Документ; аннотации перехвата разрешены","@@ -1,1 +1,1 @@\n-до\n+после",
                    UUID.randomUUID(),new Object(),"",methods,
                    Map.of(methods.get(0).newLine(),List.of(),methods.get(1).newLine(),List.of()),null,"");
            var session=new TransferSession(input,"head","tip","project","dev",List.of(c));
            field(wizard,"session",session);
            invoke(wizard,"buildTree");invoke(wizard,"show",1);
            Tree tree=(Tree)field(wizard,"tree");
            var group=tree.getItem(0).getItem(0).getItem(0);
            check(group.getItemCount()==2);
            var find=(Text)field(wizard,"find");
            find.setText("вторая");
            check(tree.getSelection()[0]==group.getItem(1) && group.getItem(0).getChecked());
            find.setText("");
            var first=group.getItem(0);
            check(first.getText(2).equals("Готово"));
            first.setChecked(false);
            Event e=new Event();e.item=first;e.detail=org.eclipse.swt.SWT.CHECK;
            tree.notifyListeners(org.eclipse.swt.SWT.Selection,e);
            check(group.getGrayed() && session.plan.selected(c.path()).size()==1);
            var draft=new TransferSession.Draft(c,session.plan.selected(c.path()));
            draft.result="Процедура Вторая()\nКонецПроцедуры";
            draft.history=new TaskUpdate.Draft(draft.result,"",null,null,null);
            session.drafts=List.of(draft);
            invoke(wizard,"show",2);invoke(wizard,"selectDraft",0);
            var editor=(StyledText)field(wizard,"result");
            editor.setText("Ручная правка");
            invoke(wizard,"show",1);invoke(wizard,"show",2);
            check(draft.result.equals("Ручная правка") && editor.getText().equals(draft.result));
            var meta=new TransferSession.Draft(c,session.plan.selected(c.path()));
            meta.metadata=List.of(new MetadataReview.Row("Реквизит","Нет","Нет","Добавить"));
            session.drafts=List.of(meta,draft);
            invoke(wizard,"selectDraft",0);
            Tree comparison=(Tree)field(wizard,"metadataTree");
            check(comparison.getColumnCount()==4 && comparison.getItem(0).getText(3).equals("Добавить"));
            var raw=(Button)field(wizard,"rawXml");
            check(raw.getEnabled() && !editor.getEditable());
            raw.setSelection(true);raw.notifyListeners(org.eclipse.swt.SWT.Selection,new Event());
            invoke(wizard,"selectDraft",1);
            check(!raw.getEnabled() && editor.getEditable() && editor.getText().equals("Ручная правка"));
            session.drafts=List.of(draft);
            draft.reviewed=true;invoke(wizard,"application");
            session.events.add(new TransferSession.Event("Пропущено","Первая","Не выбрано",null));
            invoke(wizard,"report");
            check(((Table)field(wizard,"outcomes")).getItemCount()==1);
            var file=root.resolve(c.path());
            Files.createDirectories(file.getParent());
            Files.writeString(file,"Процедура Первая()\nКонецПроцедуры\n");
            git.add().addFilepattern(".").call();
            String base=git.commit().setAuthor("Test","test@example.org").setCommitter("Test","test@example.org").setMessage("base").call().name();
            Files.writeString(file,"Процедура Первая()\n А = 1;\nКонецПроцедуры\n");
            git.add().addFilepattern(".").call();
            String tip=git.commit().setAuthor("Test","test@example.org").setCommitter("Test","test@example.org").setMessage("task").call().name();
            var included=readChanges(root,base,tip,tip,"project",new org.eclipse.core.runtime.NullProgressMonitor());
            Files.writeString(file,"Процедура Первая()\n А = 2;\nКонецПроцедуры\n");
            git.add().addFilepattern(".").call();
            String release=git.commit().setAuthor("Test","test@example.org").setCommitter("Test","test@example.org").setMessage("release").call().name();
            var m=new org.eclipse.core.runtime.NullProgressMonitor();
            var blocked=readChanges(root,base,tip,release,"project",m);
            check(blocked.get(0).conflict());
            var kept=readChanges(root,base,tip,release,"project",m,Map.of(c.path(),Files.readString(file)));
            check(kept.get(0).declined() && !kept.get(0).included());
            String initial="&НаСервере\nПроцедура Сверить(Отказ)\n А = 1;\n Б = 2;\nКонецПроцедуры";
            var edits=BslMethodAnalyzer.compareLexically(initial,initial.replace("А = 1","А = 5"));
            var partial=new Change("M",c.path(),"Модуль",c.modelState(),"",c.modelUuid(),new Object(),"",
                    edits,Map.of(edits.get(0).newLine(),List.of()),null,"",false,true);
            var review=new TransferSession(input,tip,tip,"project","dev",List.of(partial));
            field(wizard,"session",review);invoke(wizard,"show",0);invoke(wizard,"buildTree");invoke(wizard,"show",1);
            check(tree.getSelection()[0].getText(2).equals("Требуется проверка") && tree.getSelection()[0].getChecked());
            var selected=review.plan.selected(c.path());
            check(selected.size()==1 && new TransferSession.Draft(partial,selected).warnings().size()==1);
            var denied=new Change("M",c.path(),"Модуль",c.modelState()+"; недоступен для расширения","",c.modelUuid(),
                    new Object(),"",edits,partial.guards(),null,"",false,true);
            var stop=new TransferSession(input,tip,tip,"project","dev",List.of(denied));
            field(wizard,"session",stop);invoke(wizard,"buildTree");invoke(wizard,"show",1);
            check(tree.getSelection()[0].getText(2).equals("Перенос невозможен") && !tree.getSelection()[0].getChecked());
            var conflict=new TransferSession(input,tip,tip,"project","dev",blocked);
            field(wizard,"session",conflict);invoke(wizard,"buildTree");invoke(wizard,"show",1);
            check(tree.getSelection()[0].getText(2).equals("Конфликт") && ((Button)field(wizard,"resolve")).isEnabled());
            var done=new TransferSession(input,tip,tip,"project","dev",included);
            check(done.plan.complete() && done.plan.included.size()==1);
            field(wizard,"session",done);
            invoke(wizard,"show",0);
            invoke(wizard,"buildTree");invoke(wizard,"show",1);
            check(tree.getItem(0).getText().contains("Уже в основной конфигурации"));
            check(((Label)field(wizard,"planInfo")).getText().contains("останутся без изменений"));
            invoke(wizard,"buttonPressed",(Integer)field(wizard,"NEXT"));
            check(wizard.getShell()==null || wizard.getShell().isDisposed());
            System.out.println("WizardSmokeTest OK");
        } finally {
            parent.dispose();display.dispose();
            try(var files=Files.walk(root)) {
                for(var path:files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    if (Files.isRegularFile(path)) path.toFile().setWritable(true);
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
