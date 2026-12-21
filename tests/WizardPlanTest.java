package ru.cicd.edt.extensionmigrator;

import java.nio.file.Path;
import java.util.*;
import static ru.cicd.edt.extensionmigrator.TransferTest.*;
import static ru.cicd.edt.extensionmigrator.AnalyzeBranchChangesHandler.*;

public class WizardPlanTest {
    public static void main(String[] args) throws Exception {
        String old="&НаСервере\nПроцедура Проверить(Отказ)\n А = 1;\n Б = 2;\nКонецПроцедуры";
        var changed=BslMethodAnalyzer.compareLexically(old,old.replace("А = 1","А = 5"));
        var m=changed.get(0);
        var guard=Map.of(m.newLine(),List.<String>of());
        var state="найден в расширении: Форма; аннотации перехвата разрешены";
        var verified=new Change("M","src/Forms/Тест/Module.bsl","Модуль",state,"",UUID.randomUUID(),new Object(),"",changed,guard,null,"",false,true);
        var assessment=MigrationEngine.assess(verified,m);
        check(assessment.verdict()==MigrationEngine.Verdict.REVIEW && !assessment.reason().isBlank());
        var warning=new TransferPlan.Item(verified,m,TransferPlan.options(m,"AFLT-1"),"",assessment);
        check(warning.checked && warning.status==TransferPlan.Status.REVIEW);
        for(var blocked:List.of(
                new Change("M",verified.path(),"Модуль",state,"",UUID.randomUUID(),new Object(),"",changed,Map.of(),null,"",false,true),
                new Change("M",verified.path(),"Модуль",state+"; недоступен для расширения","",UUID.randomUUID(),new Object(),"",changed,guard,null,"",false,true),
                new Change("M",verified.path(),"Модуль",state,"",UUID.randomUUID(),new Object(),"",changed,guard,null,"",false,false)))
            check(MigrationEngine.assess(blocked,m).verdict()==MigrationEngine.Verdict.BLOCKED);
        var different=BslMethodAnalyzer.compareLexically(old,old.replace("Отказ","ДругойПараметр").replace("1;","4;")).get(0);
        check(MigrationEngine.assess(verified,different).verdict()==MigrationEngine.Verdict.BLOCKED);
        String path="src/project/src/Documents/Заявка/Forms/Форма/Module.bsl";
        check(TransferPlan.parents(path).equals(List.of("Документы","Заявка","Форма")));
        check(TransferPlan.parents("src/CommonModules/Расчеты/Module.bsl").equals(List.of("Общие модули","Расчеты")));
        check(TransferPlan.module("src/Documents/Заявка/ObjectModule.bsl").equals("Модуль объекта"));
        String rendered=TransferPlan.diff("diff --git a b\n--- a\n+++ b\n@@ -8,2 +8,2 @@\n-до\n+после\n без изменений");
        check(rendered.startsWith("    8       -до") && rendered.contains("          8 +после")
                && rendered.contains("    9     9  без изменений") && !rendered.contains("diff --git"));
        TransferUndo.ensure(new byte[]{1,2},new byte[]{1,2},"module");
        reject(()->TransferUndo.ensure(new byte[]{1,2},new byte[]{2,1},"module"));
        reject(()->TransferUndo.ensure(null,new byte[]{1},"module"));
        String caller="src/Documents/Заявка/ObjectModule.bsl",common="src/CommonModules/Расчеты/Module.bsl";
        var methods=BslMethodAnalyzer.compareLexically("","Процедура Первая()\n А = 1;\nКонецПроцедуры\n\nПроцедура Вторая()\n Расчеты.Проверить();\nКонецПроцедуры");
        var providers=BslMethodAnalyzer.compareLexically("","Процедура Проверить()\n А = 1;\nКонецПроцедуры");
        var all=Map.of(caller,methods,common,providers);
        var independent=Dependencies.graph(all,Map.of(caller,List.of(methods.get(0))));
        check(Dependencies.order(independent,Set.of(caller),Set.of()).equals(List.of(caller)));
        var dependent=Dependencies.graph(all,Map.of(caller,List.of(methods.get(1))));
        reject(()->Dependencies.order(dependent,Set.of(caller),Set.of()));
        var selection=List.of(methods.get(0));
        var parts=MigrationEngine.renderParts(selection,Map.of(methods.get(0).newLine(),List.of()),"Расш_","AFLT-1",Map.of());
        check(parts.size()==1 && parts.get(0).code().contains("Расш_Первая") && !parts.get(0).code().contains("Вторая"));
        if(args.length==3) {
            Path root=Path.of(args[0]);
            String current=LocalGit.current(root),head=LocalGit.commit(root,"HEAD");
            String tip=LocalGit.commit(root,args[1]);
            String base=taskBase(root,chooseDiffBase(root),tip,null);
            var changes=LocalGit.changes(root,base,tip,args[2],null);
            check(!changes.isEmpty());
            for(var c:readChanges(root,base,tip,head,args[2],new org.eclipse.core.runtime.NullProgressMonitor()))
                System.out.println(c.path()+" included="+c.included());
            System.out.println("Git: "+current+" -> "+extensionBranchName(current,args[1])+", base "+base.substring(0,10));
            for(var c:changes) {
                System.out.println(TransferPlan.parents(c.path())+" / "+TransferPlan.module(c.path()));
                check(!TransferPlan.diff(c.diff()).contains("diff --git"));
            }
            check(current.equals(LocalGit.current(root)) && head.equals(LocalGit.commit(root,"HEAD")));
        }
        System.out.println("WizardPlanTest OK");
    }
}
