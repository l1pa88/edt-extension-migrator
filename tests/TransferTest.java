package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public class TransferTest {
    interface Operation { void run() throws Exception; }
    static void reject(Operation unsafe) throws Exception {
        try { unsafe.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Expected refusal");
    }
    static void check(boolean value) {
        if (!value) throw new AssertionError();
    }
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        String form="<Form><items><id>1</id><visible>true</visible></items>\r\n"
                +"<items><id>2</id><visible>true</visible></items></Form>";
        String next=form.replace("2</id><visible>true","2</id><visible>false");
        var plan=PropertyTransfer.plan(form,next,form,true);
        check(PropertyTransfer.apply(plan,form).equals(next));
        reject(()->PropertyTransfer.apply(plan,next));
        check(PropertyTransfer.plan(form,next.replace("2</id>","3</id>"),form,true).edits().isEmpty());
        check(PropertyTransfer.plan(form,next,next,true).edits().isEmpty());
        String xml="<Document uuid=\"a\"><synonym><key>ru</key><value>А</value></synonym></Document>";
        String title=xml.replace(">А<",">Б &amp; В<");
        var synonym=PropertyTransfer.plan(xml,title,xml,false);
        String adopted=xml.replace("uuid","extendedConfigurationObject");
        reject(()->PropertyTransfer.apply(synonym,adopted));
        String editable=adopted.replace("</Document>","<extension><synonym>Extended</synonym></extension></Document>");
        check(PropertyTransfer.apply(synonym,editable).equals(editable.replace(">А<",">Б &amp; В<")));
        String base="Процедура Тест()\n А = 1;\n Б = 2;\nКонецПроцедуры";
        var method=BslMethodAnalyzer.class.getDeclaredMethod("compareLexically",String.class,String.class);
        method.setAccessible(true);
        var changes=(List<BslMethodAnalyzer.MethodChange>) method.invoke(null,base,
                base.replace("Б = 2;","Б = Общий.Расчет(); // Общий.Игнор()\n В = \"Общий.Текст()\";"));
        String handler="&ИзменениеИКонтроль(\"Тест\")\n"+base.replace("Тест","Расш_Тест");
        String insert="#Вставка\n// AFLT-2\n В = 1;\n// AFLT-2\n#КонецВставки\n";
        String existing=handler.replace(" А =",insert.replace("AFLT-2","AFLT-1")+" А =");
        String draft=handler.replace(" Б =",insert+" Б =");
        var merged=ControlledMerge.prepare(existing,draft,changes);
        String edited=merged.preview().replace("AFLT-2\n В = 1","AFLT-2\n В = 2");
        ControlledMerge.protect(merged.preview(),edited,"AFLT-2");
        check(merged.apply(existing,edited).contains("AFLT-1"));
        reject(()->ControlledMerge.prepare(existing,existing,changes));
        var together=ControlledMerge.prepare(existing,existing.replace("AFLT-1","AFLT-2").replace("В = 1;","В = 2;"),changes);
        check(ControlledMerge.sharedInsertion(together.preview(),"AFLT-2"));
        check(together.preview().indexOf("В = 1;")<together.preview().indexOf("В = 2;"));
        check(together.preview().split("#Вставка",-1).length==2);
        BslChecks.structure(together.preview(),"AFLT-2");
        reject(()->ControlledMerge.prepare(existing.replace("В = 1;","Возврат;"),existing.replace("AFLT-1","AFLT-2"),changes));
        reject(()->ControlledMerge.protect(together.preview(),together.preview().replace("В = 1;","В = 3;"),"AFLT-2"));
        reject(()->ControlledMerge.prepare("&НаКлиенте\n"+existing,draft,changes));
        reject(()->ControlledMerge.prepare(existing,"#Если Сервер Тогда\n"+draft,changes));
        reject(()->ControlledMerge.protect(merged.preview(),edited.replace("А = 1","А = 3"),"AFLT-2"));
        Path root=Files.createTempDirectory("edt-test");
        Path dir=Files.createDirectories(root.resolve("src/CommonModules/Общий"));
        Path file=dir.resolve("Module.bsl");
        try {
            check(new Dependencies(root,List.of()).check(changes).endsWith("Общий.Расчет"));
            Files.writeString(file,"Функция Расчет() Экспорт\nКонецФункции");
            check(new Dependencies(root,List.of()).check(changes).isEmpty());
        } finally {
            Files.deleteIfExists(file);
            for (Path path=dir;path.startsWith(root);path=path.getParent()) Files.delete(path);
        }
        if (args.length>0) {
            String actual=Files.readString(Path.of(args[0]));
            String changed=actual.replaceFirst("<visible>true</visible>", "<visible>false</visible>");
            check(!changed.equals(actual));
            check(PropertyTransfer.apply(PropertyTransfer.plan(actual,changed,actual,true),actual).equals(changed));
            if(actual.contains("<toolTip>") && actual.contains("<showTitle>true</showTitle>")) {
                String projected=actual.replaceFirst("(<toolTip>\\s*<key>ru</key>\\s*<value>)[^<]+","$1Проверка подсказки")
                        .replaceFirst("<showTitle>true</showTitle>","<showTitle>false</showTitle>");
                var layout=PropertyTransfer.plan(actual,projected,actual,true);
                check(layout.edits().size()==2);
                check(MetadataReview.build(layout,actual,"").stream().anyMatch(row->row.name().contains("Подсказка")));
                check(PropertyTransfer.apply(layout,actual).equals(projected));
                System.out.println("Form.form tooltip and title OK");
            }
            System.out.println("Form.form OK, chars: "+actual.length());
        }
        System.out.println("TransferTest OK");
    }
}
