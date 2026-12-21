package ru.cicd.edt.extensionmigrator;

import java.nio.file.*;
import java.util.*;
import static ru.cicd.edt.extensionmigrator.TransferTest.*;

public class FormBindingsTest {
    private static final String BUTTON="""
            <items xsi:type="form:Button">
              <name>Проверить</name>
              <id>42361</id>
              <visible>true</visible>
              <enabled>true</enabled>
              <userVisible><common>true</common></userVisible>
              <commandName>Form.Command.Проверить</commandName>
              <representation>Auto</representation>
              <autoMaxWidth>true</autoMaxWidth>
              <autoMaxHeight>true</autoMaxHeight>
              <placementArea>UserCmds</placementArea>
            </items>
            """;
    private static final String COMMAND="""
            <formCommands>
              <name>Проверить</name>
              <title><key>ru</key><value>Проверить</value></title>
              <id>42362</id>
              <use><common>true</common></use>
              <action xsi:type="form:FormCommandHandlerContainer">
                <handler><name>Проверить</name></handler>
              </action>
            </formCommands>
            """;
    private static final String CODE="""
            &НаКлиенте
            Процедура Расш_Проверить(Команда)
                Возврат;
            КонецПроцедуры
            """;
    private static String source(String base) {
        String bar="  <autoCommandBar>\n    <name>ФормаКоманднаяПанель</name>\n    <id>-1</id>";
        return base.replace(bar,bar+BUTTON)
                .replace("</form:Form>",COMMAND+"</form:Form>");
    }
    private static String generate(PropertyTransfer.Plan plan,String current,String prefix) throws Exception {
        String code=CODE;
        if(plan.handlers().contains("ФлагПриИзменении"))
            code+="\n"+CODE.replace("Проверить","ФлагПриИзменении").replace("Команда","Элемент");
        var methods=BslMethodAnalyzer.compareLexically("",code.replace("Расш_",""));
        Map<Integer,List<String>> guards=new HashMap<>();
        for(var method:methods) guards.put(method.newLine(),List.of());
        var parts=AnalyzeBranchChangesHandler.MigrationEngine.renderParts(methods,
                guards,prefix,"AFLT-1234",Map.of());
        Path dir=Files.createTempDirectory("handlers");
        try {
            var draft=TaskUpdate.prepare(dir.resolve("history"),current,"AFLT-1234",parts,plan);
            check(draft.preview().contains(prefix+"Проверить("));
            return draft.preview();
        } finally { Files.delete(dir); }
    }

    public static void main(String[] args) throws Exception {
        String base="""
                <form:Form xmlns:form="http://g5.1c.ru/v8/dt/form" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                  <autoCommandBar>
                    <name>ФормаКоманднаяПанель</name>
                    <id>-1</id>
                  </autoCommandBar>
                </form:Form>
                """;
        String feature=source(base);
        var plan=PropertyTransfer.plan(base,feature,base,true);
        if (!plan.available()) throw new AssertionError(plan.reason());
        check(plan.handlers().equals(List.of("Проверить")));
        String xml=PropertyTransfer.apply(plan,base,CODE,"Расш_");
        String path="src/Documents/Заявка/Forms/Форма/Form.form";
        var view=MetadataReview.build(plan,base,"Расш_");
        check(view.toString().contains("Команда кнопки") && view.toString().contains("Расш_Проверить"));
        check(MetadataReview.project(plan,path,p->p.equals(path)?base:CODE,"Расш_").form().equals(xml));
        reject(()->MetadataReview.project(plan,path,p->p.equals(path)?base:"","Расш_"));
        check(xml.contains("<name>Расш_Проверить</name>") && xml.contains("Form.Command.Проверить"));
        for(String invalid:List.of("",CODE+CODE,"#Если Сервер Тогда\n"+CODE+"#КонецЕсли","&Перед(\"Тест\")\n"+CODE,CODE.replace("Клиенте","Сервере"),
                CODE.replace("Команда","Команда, Другой"),CODE.replace("Команда",""),CODE.replace("Процедура","Функция")))
            reject(()->PropertyTransfer.apply(plan,base,invalid,"Расш_"));
        reject(()->PropertyTransfer.apply(plan,xml,CODE,"Расш_"));
        reject(()->PropertyTransfer.apply(PropertyTransfer.plan(base,feature.replace(COMMAND,""),base,true),base,CODE,"Расш_"));
        check(!PropertyTransfer.plan(base,feature.replace("Form.Command","Form.StandardCommand"),base,true).available());
        String field=StructureTest.FIELD.replace("<visible>","<handlers><event>OnChange</event><name>Проверить</name></handlers><visible>");
        String fieldForm=base.replace("</form:Form>",field+StructureTest.FORM_ATTRIBUTE+"</form:Form>");
        var onChange=PropertyTransfer.plan(base,fieldForm,base,true);
        check(PropertyTransfer.apply(onChange,base,CODE,"Расш_").contains("<name>Расш_Проверить</name>"));
        check(!PropertyTransfer.plan(base,fieldForm.replace("OnChange","StartChoice"),base,true).available());
        var graph=new LinkedHashMap<String,List<String>>();
        Dependencies.linkFormHandlers(graph,"A/Form.form",plan.handlers(),List.of("проверить"));
        check(Dependencies.order(graph,Set.of("A/Form.form","A/Module.bsl"),Set.of())
                .equals(List.of("A/Module.bsl","A/Form.form")));
        reject(()->Dependencies.order(graph,Set.of("A/Form.form"),Set.of()));
        String region="ОбработчикиКомандФормы";
        String grouped=TaskUpdate.insertHandler("#Область "+region+"\n#Область Вложенная\n#КонецОбласти\n#КонецОбласти",region,CODE);
        check(grouped.indexOf("Процедура")>grouped.indexOf("#КонецОбласти")
                && grouped.indexOf("Процедура")<grouped.lastIndexOf("#КонецОбласти"));
        reject(()->TaskUpdate.insertHandler(grouped+"\n"+grouped,region,CODE));
        reject(()->TaskUpdate.insertHandler("#Область Х",region,CODE));
        check(generate(plan,"","Расш_").contains("#Область "+region));
        check(generate(onChange,"","Расш_").contains("#Область ОбработчикиСобытийЭлементовШапкиФормы"));
        String service="#Область СлужебныеПроцедурыИФункции\n#КонецОбласти";
        String ordered=TaskUpdate.insertHandler(service,region,CODE);
        check(ordered.endsWith(service));
        String withEvents=TaskUpdate.insertHandler(ordered,"ОбработчикиСобытийЭлементовШапкиФормы",CODE);
        check(withEvents.endsWith(ordered));
        if (args.length==3) {
            String actual=Files.readString(Path.of(args[0])).replace("\r\n","\n");
            Path form=Path.of(args[1]), module=form.resolveSibling("Module.bsl");
            String prefix=args[2];
            String current=Files.readString(module);

            String full=source(actual).replace("</form:Form>",field.replace("Проверить","ФлагПриИзменении")+StructureTest.FORM_ATTRIBUTE+"</form:Form>");
            var integration=PropertyTransfer.plan(actual,full,actual,true);
            String next=generate(integration,current,prefix);
            String result=PropertyTransfer.apply(integration,Files.readString(form),next,prefix);
            check(result.contains("Form.Command.Проверить") && result.contains(prefix+"Проверить"));
            check(result.contains(prefix+"ФлагПриИзменении"));
            Files.writeString(form,result);
            Files.writeString(module,next);
        }
        System.out.println("FormBindingsTest OK");
    }
}
