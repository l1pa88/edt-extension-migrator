package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import org.w3c.dom.Element;
import static ru.cicd.edt.extensionmigrator.PropertyTransfer.*;
import static ru.cicd.edt.extensionmigrator.StructureTransfer.*;

/** Explicit declarations only. Do not infer effective privileges from a role file. */
final class RightsReview {
    private static final Map<String,String> LABELS=Map.ofEntries(
            Map.entry("Read","Чтение"),Map.entry("Insert","Добавление"),Map.entry("Update","Изменение"),
            Map.entry("Delete","Удаление"),Map.entry("View","Просмотр"),Map.entry("Edit","Редактирование"),
            Map.entry("Use","Использование"),Map.entry("Posting","Проведение"),
            Map.entry("setForNewObjects","Права для новых объектов"),
            Map.entry("setForAttributesByDefault","Права реквизитов по умолчанию"),
            Map.entry("independentRightsOfChildObjects","Независимые права подчинённых объектов"));

    static boolean role(String path) { return path.contains("/Roles/") && path.endsWith("/Rights.rights"); }

    private record State(Map<String,String> flags,boolean restrictions) {}
    private static State state(String text) throws Exception {
        Map<String,String> flags=new TreeMap<>();
        boolean restrictions=false;
        if (text==null) return new State(flags,false);
        Element root=parse(text);
        if (!"Rights".equals(root.getLocalName())) throw new IOException("Неизвестный формат файла прав.");
        for (Element node:children(root)) {
            String tag=node.getNodeName();
            if (!tag.equals("object")) {
                if (LABELS.containsKey(tag)) add(flags,LABELS.get(tag),node.getTextContent());
                else restrictions=true;
                continue;
            }
            String name=child(node,"name");
            if (name.isBlank()) throw new IOException("Не определён объект права.");
            for (Element right:children(node)) {
                if ("name".equals(right.getNodeName())) continue;
                if (!"right".equals(right.getNodeName())) { restrictions=true; continue; }
                String id=child(right,"name");
                if (id.isBlank()) throw new IOException("Не определено право на "+name);
                add(flags,name+" — "+LABELS.getOrDefault(id,id),child(right,"value"));
                if (children(right).size()!=2) restrictions=true;
            }
        }
        return new State(flags,restrictions);
    }

    private static void add(Map<String,String> map,String key,String value) throws IOException {
        if (!Set.of("true","false").contains(value) || map.put(key,value)!=null)
            throw new IOException("Неоднозначная настройка прав: "+key);
    }

    private static String value(String flag) {
        return flag==null?"не задано":flag.equals("true")?"разрешено":"выключено";
    }

    static String describe(String base,String feature,String release) {
        try {
            State original=state(base), task=state(feature), target=state(release);
            Set<String> keys=new TreeSet<>(original.flags.keySet());
            keys.addAll(task.flags.keySet());
            List<String> differences=new ArrayList<>();
            for (String key:keys) {
                String a=original.flags.get(key), b=task.flags.get(key), c=target.flags.get(key);
                if (Objects.equals(a,b)) continue;
                String status=Objects.equals(b,c)?"совпадает с релизом"
                        :Objects.equals(a,c)?"проверить перенос":"конфликт с релизом ("+value(c)+")";
                differences.add(key+": "+value(a)+" → "+value(b)+" · "+status);
            }
            String header="Изменений явных прав и настроек: "+differences.size()+". Роли не изменяются автоматически.";
            if (original.restrictions || task.restrictions || target.restrictions)
                header+="\nЕсть дополнительные настройки или ограничения доступа к данным. Сверьте их вручную.";
            if (base==null || feature==null || release==null) header+="\nФайл роли отсутствует в одной из версий.";
            return header+"\n"+String.join("\n",differences.stream().limit(60).toList())
                    +(differences.size()>60?"\nОстальные изменения смотрите в сравнении файла.":"");
        } catch(Exception ex) { return "Сверьте права в редакторе EDT. "+ex.getMessage(); }
    }
}
