package ru.cicd.edt.extensionmigrator;

import java.util.*;
import org.w3c.dom.Element;
import static ru.cicd.edt.extensionmigrator.PropertyTransfer.*;
import static ru.cicd.edt.extensionmigrator.StructureTransfer.*;

/** Logical changes only. UUIDs and form IDs are assigned when writing. */
final class MetadataReview {
    record Row(String name,String release,String extension,String planned,List<Row> children) {
        Row(String name,String release,String extension,String planned) {
            this(name,release,extension,planned,List.of());
        }
    }

    static String path(String key) {
        return key.replaceAll("\\[[0-9a-fA-F-]{36}\\]|\\[id=-?\\d+\\]","")
                .replaceAll("/[^/\\[]+\\[name=([^]]+)\\]"," / $1")
                .replace("/form:Form","Форма").replace("/autoCommandBar"," / Командная панель")
                .replace("/synonym[key=ru]/value"," / Синоним").replace("/title[key=ru]/value"," / Заголовок")
                .replace("/toolTip[key=ru]/value"," / Подсказка").replace("/showTitle"," / Показывать заголовок")
                .replace("/readOnly"," / Только просмотр").replace("/visible"," / Видимость")
                .replace("/enabled"," / Доступность").strip();
    }

    private static String label(Element e) {
        return switch(e.getNodeName()) {
            case "attributes" -> "Реквизит";
            case "tabularSections" -> "Табличная часть";
            case "formCommands" -> "Команда";
            default -> switch(e.getAttribute("xsi:type")) {
                case "form:FormGroup" -> "Группа";
                case "form:FormField" -> "Поле";
                case "form:Button" -> "Кнопка";
                case "form:Decoration" -> "Декорация";
                default -> "Элемент";
            };
        };
    }

    private static Row addition(Element node,String current,String position,String prefix) {
        var rows=new ArrayList<Row>();
        for(var e:children(node)) {
            switch(e.getNodeName()) {
                case "items","attributes" -> rows.add(addition(e,"—","",prefix));
                case "dataPath" -> rows.add(new Row("Путь к данным","—","—",child(e,"segments")));
                case "commandName" -> rows.add(new Row("Команда кнопки","—","—",e.getTextContent()));
                case "handlers" -> rows.add(new Row("При изменении","—","—",FormBindings.target(child(e,"name"),prefix)));
                case "action" -> {
                    for(var a:children(e)) if(a.getNodeName().equals("handler"))
                        rows.add(new Row("Обработчик","—","—",FormBindings.target(child(a,"name"),prefix)));
                }
                case "title","synonym","toolTip" -> {
                    if("ru".equals(child(e,"key")))rows.add(new Row(switch(e.getNodeName()) {
                        case "title" -> "Заголовок"; case "synonym" -> "Синоним"; default -> "Подсказка";
                    },"—","—",child(e,"value")));
                }
                case "type","valueType" -> {
                    for(var a:children(e))if("types".equals(a.getNodeName()))
                        rows.add(new Row("Тип","—","—",a.getTextContent()));
                }
            }
        }
        return new Row("+ "+label(node)+" · "+child(node,"name"),"Нет",current,
                position.isEmpty()?"Добавить":"Перед «"+position+"»",List.copyOf(rows));
    }

    static FormAdoption.Result project(Plan plan,String path,MetadataLinks.Files files,String prefix) throws Exception {
        String module=plan.handlers().isEmpty()?"":files.read(path.substring(0,path.lastIndexOf('/')+1)+"Module.bsl");
        return FormAdoption.prepare(plan,files.read(path),module,prefix,files);
    }

    static void verifyTarget(Plan plan,String original) throws Exception {
        var index=index(parse(original),true);
        for(var change:plan.additions()) {
            var parent=index.get(change.parent());
            if(parent==null) continue;
            if(children(parent).stream().anyMatch(e->change.tag().equals(e.getNodeName())
                    && change.name().equalsIgnoreCase(child(e,"name"))))
                throw new java.io.IOException("Имя «"+change.name()+"» уже занято в расширении. Сверьте элемент в EDT.");
        }
        for(var edit:plan.edits()) {
            var node=index.get(edit.key());
            if(node!=null && !node.getTextContent().equals(edit.oldValue()))
                throw new java.io.IOException(path(edit.key())+" уже изменено в расширении. Сверьте значения в EDT.");
        }
    }

    static List<Row> build(Plan plan,String original,String prefix) throws Exception {
        boolean missing=original.isBlank();
        Map<String,Element> index=missing?Map.of():index(parse(original),true);
        var result=new ArrayList<Row>();
        for(var edit:plan.edits()) {
            var node=index.get(edit.key());
            result.add(new Row(path(edit.key()),edit.oldValue(),missing?"После заимствования":
                    node==null?"Свойство не найдено":node.getTextContent(),edit.value()));
        }
        var groups=new LinkedHashMap<String,List<Row>>();
        for(var a:plan.additions()) {
            var parent=index.get(a.parent());
            String status=missing?"После заимствования":parent==null?"Нет родителя":
                    children(parent).stream().anyMatch(e->a.tag().equals(e.getNodeName())
                    && a.name().equalsIgnoreCase(child(e,"name")))?"Имя занято":"Нет";
            groups.computeIfAbsent(a.parent(),k->new ArrayList<>()).add(addition(parse(a.xml()),status,a.anchor(),prefix));
        }
        groups.forEach((key,rows)->result.add(new Row(path(key),"","","",List.copyOf(rows))));
        var links=new ArrayList<Row>();
        for(var type:plan.links().references().keySet())links.add(new Row(type,"","","Проверить заимствование"));
        for(var link:plan.links().bindings())links.add(new Row(link.path(),link.type(),"","Проверить привязку"));
        if(!links.isEmpty())result.add(new Row("Зависимости","","","",List.copyOf(links)));
        return List.copyOf(result);
    }
}
