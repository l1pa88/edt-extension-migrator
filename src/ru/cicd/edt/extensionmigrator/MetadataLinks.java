package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import org.w3c.dom.Element;
import static ru.cicd.edt.extensionmigrator.PropertyTransfer.*;
import static ru.cicd.edt.extensionmigrator.StructureTransfer.*;

/** Resolve dependencies against both Git snapshots before consulting the extension. */
record MetadataLinks(Map<String,UUID> references,List<Binding> bindings) {
    static final MetadataLinks EMPTY=new MetadataLinks(Map.of(),List.of());
    private static final String ID="[\\p{L}_][\\p{L}\\p{N}_]*";
    record Binding(String path,String ownerPath,UUID owner,String objectType,String type,UUID adopted,
            UUID section,String table,String primaryXml) {}
    interface Files { String read(String relative) throws Exception; }

    static boolean reference(String type) {
        return type.matches("(?:Catalog|Document|Enum)Ref\\."+ID);
    }

    static String path(String type) {
        if (!reference(type)) throw new IllegalArgumentException("Недопустимый тип ссылки "+type);
        String[] parts=type.split("\\.");
        return "src/"+parts[0].replace("Ref","s")+"/"+parts[1]+"/"+parts[1]+".mdo";
    }

    private static Element named(Element owner,String tag,String name) throws IOException {
        var matches=children(owner).stream().filter(e->tag.equals(e.getNodeName())
                && name.equalsIgnoreCase(child(e,"name"))).toList();
        if (matches.size()>1) throw new IOException("Повторное имя "+name);
        return matches.isEmpty()?null:matches.get(0);
    }

    static Set<String> types(Element attribute) throws IOException {
        var nodes=attribute.getElementsByTagName("types");
        var result=new TreeSet<String>();
        for(int i=0;i<nodes.getLength();i++) {
            String type=nodes.item(i).getTextContent();
            if ((!reference(type) && !Set.of("Boolean","String","Number","Date").contains(type))
                    || !result.add(type)) throw new IOException("Недопустимый или повторный тип: "+type);
        }
        if (result.isEmpty()) throw new IOException("Не задан тип "+child(attribute,"name"));
        for (String primitive:List.of("String","Number","Date")) {
            if (!result.contains(primitive)) continue;
            String tag=primitive.toLowerCase(Locale.ROOT)+"Qualifiers";
            if (attribute.getElementsByTagName(tag).getLength()!=1)
                throw new IOException("Не определены параметры типа "+primitive+" у "+child(attribute,"name")+".");
        }
        if (result.size()>1 && result.contains("String")) {
            Element qualifiers=(Element)attribute.getElementsByTagName("stringQualifiers").item(0);
            if (!child(qualifiers,"length").matches("[1-9][0-9]*"))
                throw new IOException("Для строки в составном типе задайте ограниченную длину: "+child(attribute,"name"));
        }
        return result;
    }

    private static String type(Element attribute) throws IOException {
        return String.join(", ",types(attribute));
    }

    private static Element table(Element form,String key,String expected,boolean required) throws IOException {
        Element parent=index(form,false).get(key);
        if (parent==null || !"form:Table".equals(parent.getAttribute("xsi:type")))
            throw new IOException("В форме отсутствует таблица "+expected);
        var paths=children(parent).stream().filter(e->"dataPath".equals(e.getNodeName())).toList();
        if (paths.size()>1 || paths.isEmpty() && required || !paths.isEmpty()
                && !expected.equals(child(paths.get(0),"segments")))
            throw new IOException("Проверьте путь таблицы "+expected);
        return parent;
    }

    private static String primary(Element form,String name) throws IOException {
        Element attr=named(form,"attributes",name);
        if (attr==null || !"true".equals(child(attr,"main")))
            throw new IOException("Заимствуйте основной реквизит формы «"+name+"» в редакторе EDT.");
        var values=attr.getElementsByTagName("types");
        if (values.getLength()!=1) throw new IOException("Неоднозначный основной реквизит "+name);
        return values.item(0).getTextContent();
    }

    private static UUID identity(Element root,String kind,String name,boolean borrowed) throws IOException {
        if (!kind.equals(root.getLocalName()) || !name.equals(child(root,"name"))
                || borrowed && !"Adopted".equals(child(root,"objectBelonging")))
            throw new IOException("Не подтверждён объект "+kind+"."+name);
        return UUID.fromString(root.getAttribute(borrowed?"extendedConfigurationObject":"uuid"));
    }

    static MetadataLinks resolve(List<Addition> additions,String relative,Files source,Files release) throws Exception {
        Set<String> types=new LinkedHashSet<>(), paths=new LinkedHashSet<>();
        Map<String,String> tables=new HashMap<>();
        for (Addition addition:additions) {
            boolean column="form:Table".equals(addition.parentType());
            if (column && !addition.handlers().isEmpty())
                throw new IOException("Обработчики колонок согласуйте в EDT.");
            boolean linked=false;
            for (Element e:all(parse(addition.xml()))) {
                if ("types".equals(e.getNodeName()) && reference(e.getTextContent())) types.add(e.getTextContent());
                if (addition.form() && "dataPath".equals(e.getNodeName())) {
                    String value=child(e,"segments");
                    if (column) {
                        if (linked || !value.matches(ID+"\\."+ID+"\\."+ID))
                            throw new IOException("Для колонки нужен путь Объект.ТабличнаяЧасть.Реквизит.");
                        linked=true;
                        if (tables.put(value,addition.parent())!=null)
                            throw new IOException("Повторная привязка колонки "+value);
                    } else if (value.chars().filter(c->c=='.').count()>1)
                        throw new IOException("Для пути "+value+" нужна колонка таблицы.");
                    if (value.contains(".")) paths.add(value);
                }
            }
            if (column && !linked) throw new IOException("Колонка без привязки данных.");
        }
        if (types.isEmpty() && paths.isEmpty()) return EMPTY;
        if (source==null || release==null) throw new IOException("Для проверки связей нужны основная конфигурация и релиз.");
        List<Binding> bindings=new ArrayList<>();
        if (!paths.isEmpty()) {
            var match=java.util.regex.Pattern.compile("src/(Documents|Catalogs)/("+ID+")/Forms/("+ID+")/Form\\.form").matcher(relative);
            if (!match.matches()) throw new IOException("Путь к объекту поддерживается у форм документов и справочников.");
            String name=match.group(2), kind=match.group(1).substring(0,match.group(1).length()-1);
            String ownerPath=path(kind+"Ref."+name);
            Element from=parse(source.read(ownerPath)), to=parse(release.read(ownerPath));
            UUID owner=identity(from,kind,name,false);
            if (!owner.equals(identity(to,kind,name,false))) throw new IOException("Сменился UUID владельца формы "+name);
            String formName=match.group(3);
            Element sourceForm=named(from,"forms",formName), releaseForm=named(to,"forms",formName);
            if (sourceForm==null || releaseForm==null || !UUID.fromString(sourceForm.getAttribute("uuid"))
                    .equals(UUID.fromString(releaseForm.getAttribute("uuid"))))
                throw new IOException("В релизе отсутствует исходная форма "+formName+" или изменился её UUID.");
            Element original=parse(source.read(relative)), current=parse(release.read(relative));
            for (String value:paths) {
                if (!tables.containsKey(value) && !value.matches(ID+"\\."+ID)) throw new IOException("Сложный путь требует проверки в EDT: "+value);
                String[] parts=value.split("\\.");
                String objectType=kind+"Object."+name;
                if (!objectType.equals(primary(original,parts[0])) || !objectType.equals(primary(current,parts[0])))
                    throw new IOException("Другой тип основного реквизита: "+value);
                Element sourceParent=from, targetParent=to;
                UUID section=null;
                if (parts.length==3) {
                    String tablePath=parts[0]+"."+parts[1];
                    table(original,tables.get(value),tablePath,true);
                    table(current,tables.get(value),tablePath,true);
                    sourceParent=named(from,"tabularSections",parts[1]);
                    targetParent=named(to,"tabularSections",parts[1]);
                    if (sourceParent==null || targetParent==null || !sourceParent.getAttribute("uuid").equals(targetParent.getAttribute("uuid")))
                        throw new IOException("Табличная часть отсутствует или изменилась в релизе: "+parts[1]);
                    section=UUID.fromString(targetParent.getAttribute("uuid"));
                }
                String column=parts[parts.length-1];
                Element attr=named(sourceParent,"attributes",column), prior=named(targetParent,"attributes",column);
                if (attr==null) throw new IOException("Нет реквизита источника "+value);
                String type=type(attr);
                if (prior!=null && (!type.equals(type(prior)) || !attr.getAttribute("uuid").equals(prior.getAttribute("uuid"))))
                    throw new IOException("В релизе отличается реквизит "+value);
                types.addAll(types(attr).stream().filter(MetadataLinks::reference).toList());
                Element main=named(current,"attributes",parts[0]);
                if (!child(main,"id").equals(child(named(original,"attributes",parts[0]),"id")))
                    throw new IOException("Изменился идентификатор основного реквизита формы.");
                bindings.add(new Binding(value,ownerPath,owner,objectType,type,
                        prior==null?null:UUID.fromString(prior.getAttribute("uuid")),section,tables.get(value),serialize(main)));
            }
        }
        Map<String,UUID> refs=new LinkedHashMap<>();
        for (String ref:types) {
            String[] parts=ref.split("\\.");
            String kind=parts[0].replace("Ref","");
            UUID uuid=identity(parse(source.read(path(ref))),kind,parts[1],false);
            if (!uuid.equals(identity(parse(release.read(path(ref))),kind,parts[1],false)))
                throw new IOException("В релизе другой UUID у "+ref);
            refs.put(ref,uuid);
        }
        return new MetadataLinks(Map.copyOf(refs),List.copyOf(bindings));
    }

    Set<String> verify(Element root,Files extension,String relative) throws Exception {
        if ((!references.isEmpty() || !bindings.isEmpty()) && extension==null)
            throw new IOException("Требуется проверка проекта расширения.");
        Element configuration=references.isEmpty()?null:parse(extension.read("src/Configuration/Configuration.mdo"));
        for (var entry:references.entrySet()) {
            String ref=entry.getKey();
            String[] parts=ref.split("\\.");
            String kind=parts[0].replace("Ref","");
            String collection=kind.toLowerCase(Locale.ROOT)+"s";
            if (children(configuration).stream().filter(e->collection.equals(e.getNodeName())
                    && (kind+"."+parts[1]).equals(e.getTextContent())).count()!=1)
                throw new IOException("Заимствуйте "+kind+"."+parts[1]+" через команду «Заимствовать объекты…».");
            Element target=parse(extension.read(path(ref)));
            if (!entry.getValue().equals(identity(target,parts[0].replace("Ref",""),parts[1],true)))
                throw new IOException("Проверьте заимствование "+ref);
        }
        Set<String> available=new LinkedHashSet<>();
        Element metadata=null, base=null;
        if (!bindings.isEmpty()) {
            String snapshot=relative.substring(0,relative.lastIndexOf('/')+1)+"BaseForm/Form.form";
            base=parse(extension.read(snapshot));
            metadata=parse(extension.read(bindings.get(0).ownerPath));
        }
        for (Binding b:bindings) {
            String[] parts=b.path.split("\\.");
            String[] owner=b.objectType.split("\\.");

            if (!b.owner.equals(identity(metadata,owner[0].replace("Object",""),owner[1],true)))
                throw new IOException("Другой владелец формы "+b.path);

            if (!b.objectType.equals(primary(root,parts[0])) || !b.objectType.equals(primary(base,parts[0]))
                    || !child(named(root,"attributes",parts[0]),"id").equals(child(named(base,"attributes",parts[0]),"id")))
                throw new IOException("Проверьте основной реквизит формы "+parts[0]);
            Element container=metadata;
            if (b.section!=null) {
                String expected=parts[0]+"."+parts[1];
                table(root,b.table,expected,false);
                table(base,b.table,expected,false);
                container=named(metadata,"tabularSections",parts[1]);
                if (container==null || !"Adopted".equals(child(container,"objectBelonging"))
                        || !b.section.toString().equals(container.getAttribute("extendedConfigurationObject")))
                    throw new IOException("Заимствуйте табличную часть "+parts[1]+" в EDT.");
            }
            Element attr=named(container,"attributes",parts[parts.length-1]);
            if (attr==null || !b.type.equals(type(attr)) || (b.adopted==null
                    ? attr.hasAttribute("extendedConfigurationObject") || "Adopted".equals(child(attr,"objectBelonging"))
                    : !"Adopted".equals(child(attr,"objectBelonging")) || !b.adopted.toString().equals(attr.getAttribute("extendedConfigurationObject"))))
                throw new IOException("Сначала перенесите или заимствуйте реквизит "+b.path+" в EDT.");
            available.add(b.path);
        }
        return available;
    }
}
