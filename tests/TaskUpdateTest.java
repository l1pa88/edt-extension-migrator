package ru.cicd.edt.extensionmigrator;

import java.nio.file.*;
import java.util.*;
import static ru.cicd.edt.extensionmigrator.TransferTest.*;

public class TaskUpdateTest {
    private static final String BASE="Процедура Тест()\n А = 1;\n Б = 2;\n В = 3;\nКонецПроцедуры";
    private static final String TASK="AFLT-42";
    static List<TaskUpdate.Part> render(String base,String next,String choice) {
        var methods=BslMethodAnalyzer.compareLexically(base,next);
        var guards=new HashMap<Integer,List<String>>();
        for(var m:methods) guards.put(m.newLine(),List.of());
        return AnalyzeBranchChangesHandler.MigrationEngine.renderParts(methods,guards,"Казна_",TASK,Map.of("Тест",choice));
    }
    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory("edt-transfer-test");
        Path key=TaskUpdate.location(dir,"test");
        try {
            String common="src/CommonModules/Расчеты/Module.bsl", caller="src/Documents/Заявка/ObjectModule.bsl";
            var graph=Dependencies.graph(Map.of(common,BslMethodAnalyzer.compareLexically(BASE,BASE.replace("1;","2;")),
                    caller,BslMethodAnalyzer.compareLexically(BASE,BASE.replace("1;","Расчеты.Тест();"))));
            check(Dependencies.order(graph,Set.of(caller,common),Set.of()).equals(List.of(common,caller)));
            reject(()->Dependencies.order(graph,Set.of(caller),Set.of()));
            reject(()->Dependencies.order(Map.of(common,List.of(caller),caller,List.of(common)),Set.of(caller,common),Set.of()));
            var around=render(BASE,BASE.replace("Б = 2","Б = 9"),"Вместо").get(0).code();
            check(around.contains("&Вместо") && around.indexOf("А = 1;")<around.indexOf("// "+TASK));
            var a=render(BASE,BASE.replace("Б = 2","Б = 4"),"ИзменениеИКонтроль");
            var b=render(BASE,BASE.replace("Б = 2","Б = 5"),"ИзменениеИКонтроль");
            var first=TaskUpdate.prepare(key,"",TASK,a);
            reject(()->TaskUpdate.prepare(key,first.preview(),TASK,a));
            var otherDesk=TaskUpdate.prepare(key,first.preview(),TASK,b);
            check(otherDesk.review()!=null && otherDesk.review().blocks().size()==1 && !Files.exists(key));
            check(otherDesk.review().blocks().get(0).ancestor().contains("Б = 2;"));
            check(otherDesk.review().resolve(List.of(" Б = 9;")).contains("Б = 9;"));
            reject(()->TaskUpdate.prepare(key,first.preview().replace("А = 1;","А = 111;"),TASK,b));
            reject(()->TaskUpdate.prepare(key,first.preview(),TASK,render(BASE,BASE.replace("А = 1","А = 7"),"ИзменениеИКонтроль")));
            String joined=first.preview().replaceFirst("// AFLT-42","// AFLT-17\n РучнойКод();\n // AFLT-17\n // AFLT-42");
            var remote=TaskUpdate.prepare(key,joined,TASK,b);
            check(remote.preview().contains("РучнойКод();") && remote.preview().contains("Б = 5;"));
            reject(()->ControlledMerge.protectColleagues(joined,joined.replace("РучнойКод();",""),TASK));
            reject(()->ControlledMerge.protectColleagues(joined,joined.replace("AFLT-17","AFLT-19"),TASK));
            first.remember();
            reject(()->TaskUpdate.prepare(key,first.preview(),TASK,render(BASE.replace("А = 1","А = 11"),
                    BASE.replace("А = 1","А = 11").replace("Б = 2","Б = 6"),"ИзменениеИКонтроль")));
            reject(()->TaskUpdate.prepare(key,first.preview(),TASK,a));
            String manual="// Ручная правка\n"+first.preview();
            var update=TaskUpdate.prepare(key,manual,TASK,b);
            check(update.preview().startsWith("// Ручная правка") && update.preview().contains("Б = 5;"));
            check(!update.preview().contains("Б = 4;"));
            reject(()->TaskUpdate.prepare(key,manual.replace("Б = 4;","Б = 6;"),TASK,b));
            var resolved=TaskUpdate.prepare(key,first.preview().replace("Б = 4;","Б = 6;"),TASK,b,null,true);
            check(resolved.preview().contains("Б = 5;"));
            var overlap=LocalGit.conflicts(resolved.original(),resolved.prior().generated(),resolved.state().generated());
            String custom=overlap.resolve(List.of(" Б = 7;"));
            ControlledMerge.protect(resolved.preview(),custom,TASK);
            check(custom.contains("Б = 7;") && !custom.contains("Б = 5;"));
            reject(()->TaskUpdate.prepare(key,manual.replace("Б = 4;","Б = 6;"),TASK,b,null,true));
            update.remember();
            update.undo();
            check(TaskUpdate.prepare(key,manual,TASK,b).preview().equals(update.preview()));
            first.undo();
            var deletion=render(BASE,BASE.replace(" Б = 2;\n",""),"ИзменениеИКонтроль");
            String code=TaskUpdate.prepare(key,"",TASK,deletion).preview();
            check(BslChecks.project(code,false).contains("Б = 2;"));
            check(!BslChecks.project(code,true).contains("Б = 2;"));
            reject(()->BslChecks.structure(code.replace("#КонецУдаления",""),TASK));
            reject(()->BslChecks.structure(code+code,TASK));
            var after=render(BASE,BASE.replace("КонецПроцедуры"," Лог();\nКонецПроцедуры"),"После");
            String existing=after.get(0).code().replace(TASK,"AFLT-1").replace("Лог();","Запись();");
            var both=TaskUpdate.prepare(key,existing,TASK,after);
            check(both.preview().contains("Запись();") && both.preview().contains("Лог();"));
            check(both.preview().split("&После",-1).length==2);
            var pair=render(BASE+"\n"+BASE.replace("Тест","ТестДва"),
                    (BASE+"\n"+BASE.replace("Тест","ТестДва")).replace("Б = 2","Б = 5"),"ИзменениеИКонтроль");
            String prior=render(BASE,BASE.replace("А = 1","А = 11"),"ИзменениеИКонтроль").get(0).code().replace(TASK,"AFLT-1");
            var initialPair=TaskUpdate.prepare(key,prior,TASK,pair);
            String combined=initialPair.preview();
            initialPair.remember();
            String withManual=combined.replace("Б = 5;","Б = 8;").replaceFirst("Б = 8;","Б = 5;");
            var one=TaskUpdate.prepare(key,withManual,TASK,a,null,false,true);
            check(one.preview().contains("Б = 4;") && one.preview().contains("Б = 8;") && one.preview().contains("А = 11;"));
            check(ControlledMerge.outsideSelected(withManual,List.of("Тест")).equals(
                    ControlledMerge.outsideSelected(one.preview(),List.of("Тест"))));
            reject(()->TaskUpdate.prepare(key,withManual,TASK,render(BASE,BASE.replace("Б = 2","Б = 3"),"Вместо"),null,false,true));
            initialPair.undo();
            check(combined.contains("А = 11;") && combined.contains("Казна_ТестДва") && combined.contains("AFLT-1"));
            check(!BslChecks.outside("Перем А;\n"+BASE).equals(BslChecks.outside(BASE)));
            check(BslMethodAnalyzer.compareLexically(BASE,BASE.replace("КонецПроцедуры"," Лог(Б);\nКонецПроцедуры"))
                    .get(0).recommendation().contains("&ИзменениеИКонтроль"));
            check(BslMethodAnalyzer.compareLexically(BASE,BASE.replace("А = 1;","Возврат;\n А = 1;"))
                    .get(0).recommendation().contains("&ИзменениеИКонтроль"));
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(key.getParent());
            Files.delete(dir);
        }
        System.out.println("TaskUpdateTest OK");
    }
}
