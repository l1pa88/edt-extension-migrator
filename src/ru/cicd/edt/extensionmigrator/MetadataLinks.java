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
    record Binding(String path,String ownerPath,UUID owner,String objectType,String type,UUID adopted) {}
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

    private static String type(Element attribute) throws IOException {
        var types=attribute.getElementsByTagName("types");
        if (types.getLength()!=1) throw new IOException("Ожидался один тип у "+child(attribute,"name"));
        return types.item(0).getTextContent();
    }

    private static String primary(Element form,String name) throws IOException {
        Element attr=named(form,"attributes",name);
        if (attr==null || !"true".equals(child(attr,"main")))
            throw new IOException("Заимствуйте основной реквизит формы «"+name+"» в редакторе EDT.");
        return type(attr);
    }

    private static UUID identity(Element root,String kind,String name,boolean borrowed) throws IOException {
        if (!kind.equals(root.getLocalName()) || !name.equals(child(root,"name"))
                || borrowed && !"Adopted".equals(child(root,"objectBelonging")))
            throw new IOException("Не подтверждён объект "+kind+"."+name);
        return UUID.fromString(root.getAttribute(borrowed?"extendedConfigurationObject":"uuid"));
    }

    static MetadataLinks resolve(List<Addition> additions,String relative,Files source,Files release) throws Exception {
        Set<String> types=new LinkedHashSet<>(), paths=new LinkedHashSet<>();
        for (Addition addition:additions) {
            for (Element e:all(parse(addition.xml()))) {
                if ("types".equals(e.getNodeName()) && reference(e.getTextContent())) types.add(e.getTextContent());
                if (addition.form() && "dataPath".equals(e.getNodeName())) {
                    String value=child(e,"segments");
                    if (value.contains(".")) paths.add(value);
                }
            }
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
                if (!value.matches(ID+"\\."+ID)) throw new IOException("Сложный путь требует проверки в EDT: "+value);
                String[] parts=value.split("\\.");
                String objectType=kind+"Object."+name;
                if (!objectType.equals(primary(original,parts[0])) || !objectType.equals(primary(current,parts[0])))
                    throw new IOException("Другой тип основного реквизита: "+value);
                Element attr=named(from,"attributes",parts[1]), prior=named(to,"attributes",parts[1]);
                if (attr==null) throw new IOException("Нет реквизита источника "+value);
                String type=type(attr);
                if (prior!=null && (!type.equals(type(prior)) || !attr.getAttribute("uuid").equals(prior.getAttribute("uuid"))))
                    throw new IOException("В релизе отличается реквизит "+value);
                if (reference(type)) types.add(type);
                else if (!Set.of("Boolean","String","Number","Date").contains(type))
                    throw new IOException("Неподдерживаемый тип реквизита "+value);
                bindings.add(new Binding(value,ownerPath,owner,objectType,type,
                        prior==null?null:UUID.fromString(prior.getAttribute("uuid"))));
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
            Element attr=named(metadata,"attributes",parts[1]);
            if (attr==null || !b.type.equals(type(attr)) || (b.adopted==null
                    ? attr.hasAttribute("extendedConfigurationObject") || "Adopted".equals(child(attr,"objectBelonging"))
                    : !"Adopted".equals(child(attr,"objectBelonging")) || !b.adopted.toString().equals(attr.getAttribute("extendedConfigurationObject"))))
                throw new IOException("Сначала перенесите или заимствуйте реквизит "+b.path+" в EDT.");
            available.add(b.path);
        }
        return available;
    }
}
