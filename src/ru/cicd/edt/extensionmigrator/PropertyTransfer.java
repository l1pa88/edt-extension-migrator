package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;
import org.xml.sax.InputSource;

/** Apply only reviewed property edits and separately verified structural additions. */
final class PropertyTransfer {
    static final String INCLUDED="Свойства и структура уже учтены в релизе.";
    record Edit(String key, String oldValue, String value) {}
    record Plan(List<Edit> edits, List<StructureTransfer.Addition> additions, String reason,MetadataLinks links,String relative) {
        Plan(List<Edit> edits,String reason) { this(edits,List.of(),reason,MetadataLinks.EMPTY,""); }
        boolean included() {return INCLUDED.equals(reason);}
        boolean available() { return reason.isBlank() && (!edits.isEmpty() || !additions.isEmpty()); }
        List<String> handlers() {
            return additions.stream().flatMap(a->a.handlers().stream()).distinct().toList();
        }
        String description(String prefix) {
            String result=description();
            for(String type:links.references().keySet()) result+="\nТребуется заимствование: "+type;
            for(var binding:links.bindings()) result+="\nПуть данных: "+binding.path()+" ("+binding.type()+")";
            for (String name:handlers()) result+="\nОбработчик формы: "+name+" → "+FormBindings.target(name,prefix);
            if (additions.stream().allMatch(StructureTransfer.Addition::form)) return result;
            if (prefix.isBlank()) return result+"\nНе удалось определить префикс расширения. Проверьте имена вручную.";
            var unprefixed=additions.stream().filter(a->!a.form()).flatMap(a->a.names().stream())
                    .filter(name->!name.regionMatches(true,0,prefix,0,prefix.length())).distinct().toList();
            return unprefixed.isEmpty() ? result : result+"\nИмена без префикса «"+prefix+"»: "
                    +String.join(", ",unprefixed)+". Имена сохранятся для совместимости с кодом. Сверьте правила проекта.";
        }
        String description() {
            if (!reason.isBlank()) return reason;
            return java.util.stream.Stream.concat(
                    additions.stream().map(StructureTransfer.Addition::description),
                    edits.stream().map(e -> e.key + "   " + e.oldValue + " → " + e.value))
                    .collect(java.util.stream.Collectors.joining("\n"));
        }
    }

    static Element parse(String xml) throws Exception {
        var f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        return f.newDocumentBuilder().parse(new InputSource(new StringReader(xml.replaceFirst("^\ufeff","")))).getDocumentElement();
    }

    static String child(Element node,String name) {
        for (Node n=node.getFirstChild();n!=null;n=n.getNextSibling())
            if (n instanceof Element e && name.equals(e.getNodeName())) return e.getTextContent();
        return "";
    }

    private static void collect(Element e,String parent,Map<String,Element> values, boolean extension) {
        String key = parent + "/" + e.getNodeName();
        String uuid = e.getAttribute(extension ? "extendedConfigurationObject" : "uuid");
        if (!uuid.isBlank()) key += "[" + uuid + "]";
        for (String id : List.of("name","key","id")) {
            String v = child(e,id);
            if (!v.isBlank()) key += "[" + id + "=" + v + "]";
        }
        if (values.containsKey(key)) values.put(key,null);
        else values.put(key,e);
        for (Node n=e.getFirstChild();n!=null;n=n.getNextSibling())
            if (n instanceof Element nested) collect(nested,key,values,extension);
    }

    static Map<String,Element> index(Element root,boolean extension) {
        var result = new LinkedHashMap<String,Element>();
        collect(root,"",result,extension);
        return result;
    }

    static Plan plan(String base,String feature,String target,boolean form) {
        return plan(base,feature,target,form,"",null,null);
    }

    static Plan plan(String base,String feature,String target,boolean form,String relative,
            MetadataLinks.Files source,MetadataLinks.Files release) {
        try {
            Element a=parse(base), b=parse(feature), c=parse(target);
            StructureTransfer.normalize(a);
            StructureTransfer.normalize(b);
            StructureTransfer.normalize(c);
            if(b.isEqualNode(c))return new Plan(List.of(),INCLUDED);
            var additions=StructureTransfer.extract(a,b,c,form);
            Map<String,Element> old=index(a,false), next=index(b,false), releaseNodes=index(c,false);
            List<Edit> edits=new ArrayList<>();
            for (var item: old.entrySet()) {
                String key=item.getKey();
                if (!(key.endsWith("/synonym[key=ru]/value") || form && (key.endsWith("/title[key=ru]/value")
                        || key.endsWith("/toolTip[key=ru]/value") || key.endsWith("/showTitle")
                        || key.endsWith("/visible") || key.endsWith("/enabled") || key.endsWith("/readOnly")))) continue;
                Element x=item.getValue(), y=next.get(key), z=releaseNodes.get(key);
                if (x==null || y==null || z==null || x.isEqualNode(y)) continue;
                if (x.getChildNodes().getLength()!=1 || x.getFirstChild().getNodeType()!=Node.TEXT_NODE) continue;
                String from=x.getTextContent(), to=y.getTextContent();
                if (to.isBlank())continue;
                if(!z.getTextContent().equals(from) && !z.getTextContent().equals(to))
                    throw new IOException("Свойство "+MetadataReview.path(key)+" изменено в релизе и в задаче. Релиз — «"
                            +z.getTextContent()+"», задача — «"+to+"». Согласуйте значение в EDT.");
                if (!z.getTextContent().equals(to)) edits.add(new Edit(key,from,to));
                x.setTextContent(to);
            }
            if (!a.isEqualNode(b)) return new Plan(List.of(),"Изменены структура, связи или неподдерживаемые свойства. Перенесите файл через редактор EDT.");
            return new Plan(List.copyOf(edits),additions,edits.isEmpty() && additions.isEmpty() ? INCLUDED : "",
                    MetadataLinks.resolve(additions,relative,source,release),relative);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Plan(List.of(),"Проверка связей отменена.");
        } catch (IOException ex) { return new Plan(List.of(),ex.getMessage()); }
        catch(Exception ex) { return new Plan(List.of(),"Невозможно сопоставить XML. " + ex.getMessage()); }
    }

    static String apply(Plan plan,String xml) throws Exception {
        return apply(plan,xml,"","");
    }

    static String apply(Plan plan,String xml,String module,String prefix) throws Exception {
        return apply(plan,xml,module,prefix,null);
    }

    static String apply(Plan plan,String xml,String module,String prefix,MetadataLinks.Files extension) throws Exception {
        if (!plan.available()) throw new IOException(plan.reason);
        Element root=parse(xml);
        var values=index(root,true);
        for (Edit edit:plan.edits) {
            Element dest=values.get(edit.key);
            if (dest==null || !dest.getTextContent().equals(edit.oldValue) || dest.getChildNodes().getLength()!=1
                    || dest.getFirstChild().getNodeType()!=Node.TEXT_NODE)
                throw new IOException("Свойство отсутствует или изменено в расширении. " + edit.key);
            if (edit.key.endsWith("/synonym[key=ru]/value")) {
                Element owner = (Element) dest.getParentNode().getParentNode();
                boolean writable = false;
                for (Node n=owner.getFirstChild();n!=null;n=n.getNextSibling())
                    if (n instanceof Element e && "extension".equals(e.getNodeName()))
                        writable = "Extended".equals(child(e,"synonym"));
                if (!writable) throw new IOException("Синоним не отмечен как расширяемый в EDT. " + edit.key);
            }
            dest.setTextContent(edit.value);
        }
        // Keep byte layout outside the exact text nodes. Prove identity by reparsing.
        String result=xml;
        for (Edit edit:plan.edits) {
            String tag=values.get(edit.key).getNodeName();
            String needle="<"+tag+">"+escape(edit.oldValue)+"</"+tag+">";
            String replacement="<"+tag+">"+escape(edit.value)+"</"+tag+">";
            NodeList nodes=root.getElementsByTagName(tag);
            int ordinal=0;
            while (ordinal<nodes.getLength() && nodes.item(ordinal)!=values.get(edit.key)) ordinal++;
            var match=java.util.regex.Pattern.compile("<"+tag+"(?=[\\s/>])").matcher(result);
            for (int i=0;i<=ordinal;i++)
                if (!match.find()) throw new IOException("Не найдено свойство " + edit.key);
            int offset=match.start();
            if (!result.startsWith(needle,offset)) throw new IOException("Неоднозначное свойство " + edit.key);
            result=result.substring(0,offset)+replacement+result.substring(offset+needle.length());
        }
        if (!root.isEqualNode(parse(result))) throw new IOException("Проверка результата XML не пройдена.");
        return StructureTransfer.apply(plan.additions,result,module,prefix,plan.links.verify(root,extension,plan.relative));
    }
    private static String escape(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }
}
