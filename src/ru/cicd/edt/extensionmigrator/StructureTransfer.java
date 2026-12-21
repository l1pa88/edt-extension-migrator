package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.util.*;
import java.util.regex.*;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.*;
import static ru.cicd.edt.extensionmigrator.PropertyTransfer.*;

/** Addition-only changes. Existing siblings and extension identities are immutable. */
final class StructureTransfer {
    record Addition(String parent,String parentType,String tag,String name,String anchor,String xml,boolean form,List<String> names,List<String> handlers) {
        String description() {
            String label=switch(tag) {
                case "attributes" -> form ? "Реквизит формы" : "Реквизит";
                case "tabularSections" -> "Табличная часть";
                case "formCommands" -> "Команда формы";
                case "items" -> "Элемент формы";
                default -> throw new IllegalStateException(tag);
            };
            String path=parent.replaceAll("\\[[0-9a-fA-F-]{36}\\]|\\[id=\\d+\\]","")
                    .replaceAll("/[^/\\[]+\\[name=([^]]+)\\]"," / $1").replace("/form:Form","Форма").strip();
            return "+ "+label+" «"+name+"» → "+path
                    +(names.size()>1 ? " ("+String.join(", ",names.subList(1,names.size()))+")" : "");
        }
    }

    private static boolean parentTypeMatches(Element parent,Addition change) {
        return parent.getAttribute("xsi:type").equals(change.parentType);
    }

    static UUID formUuid(String ownerXml,String name,boolean extension) throws IOException {
        try {
            Element owner=parse(ownerXml);
            UUID result=null;
            for(Element e:children(owner)) {
                if (!"forms".equals(e.getNodeName()) || !name.equalsIgnoreCase(child(e,"name"))) continue;
                if (result!=null || extension && !"Adopted".equals(child(e,"objectBelonging")))
                    throw new IOException("Неоднозначная или собственная форма "+name);
                result=UUID.fromString(e.getAttribute(extension ? "extendedConfigurationObject" : "uuid"));
            }
            if (result==null) throw new IOException("Не найдена форма "+name);
            return result;
        } catch (IOException ex) { throw ex; }
        catch (Exception ex) { throw new IOException("Не удалось проверить UUID формы "+name,ex); }
    }

    static List<Element> children(Element parent) {
        List<Element> nodes=new ArrayList<>();
        for(Node n=parent.getFirstChild();n!=null;n=n.getNextSibling())
            if(n instanceof Element e) nodes.add(e);
        return nodes;
    }

    static void normalize(Element root) {
        for(Node n=root.getFirstChild(),next;n!=null;n=next) {
            next=n.getNextSibling();
            if(n instanceof Element e) normalize(e);
            else if(n.getNodeType()==Node.TEXT_NODE && n.getNodeValue().isBlank()
                    && (n.getNextSibling()!=null || n.getPreviousSibling()!=null)) root.removeChild(n);
        }
    }

    private static boolean allowed(Element parent,Element e,boolean form) {
        String tag=e.getNodeName();
        boolean root=parent.getParentNode() instanceof Document;
        if(form) return root && Set.of("attributes","formCommands").contains(tag) || tag.equals("items") &&
                (root || parent.getNodeName().equals("autoCommandBar") || parent.getAttribute("xsi:type").equals("form:FormGroup")
                        || parent.getAttribute("xsi:type").equals("form:Table") && "form:FormField".equals(e.getAttribute("xsi:type")));
        if(root) return Set.of("Document","Catalog","Report","DataProcessor").contains(parent.getLocalName())
                && Set.of("attributes","tabularSections").contains(tag);
        return parent.getNodeName().equals("tabularSections") && tag.equals("attributes");
    }

    private static void validate(Element node,boolean form) throws IOException {
        String name=child(node,"name");
        if (!name.matches("[\\p{L}_][\\p{L}\\p{N}_]*")) throw new IOException("Недопустимое имя: "+name);
        if (!form) {
            if (node.hasAttribute("extendedConfigurationObject") || !node.hasAttribute("uuid"))
                throw new IOException("Некорректная идентичность реквизита "+name);
            UUID.fromString(node.getAttribute("uuid"));
        } else if (!child(node,"id").matches("[0-9]+")) throw new IOException("Нет ID элемента "+name);
        if (node.getNodeName().equals("attributes")) {
            MetadataLinks.types(node);
        }
        if (node.getNodeName().equals("items") && !Set.of("form:FormField","form:FormGroup","form:Decoration","form:Button")
                .contains(node.getAttribute("xsi:type"))) throw new IOException("Неподдерживаемый тип элемента "+name);
        if (node.getNodeName().equals("tabularSections") && node.getElementsByTagName("producedTypes").getLength()!=1)
            throw new IOException("У табличной части отсутствует описание типов "+name);
        if (!form) for (String tag:List.of("handlers","action","commandName"))
            if (node.getElementsByTagName(tag).getLength()!=0) throw new IOException("Недопустимая связь "+tag);
        for (String tag:List.of("commands","formCommands","extension","objectBelonging",
                "choiceParameters","choiceParameterLinks","linksByType","columns","additionalColumns","customProperties"))
            if (node.getElementsByTagName(tag).getLength()!=0)
                throw new IOException("Связь "+tag+" у «"+name+"» требует ручного переноса в EDT.");
        for (Element e:children(node))
            if (Set.of("items","attributes").contains(e.getNodeName())) validate(e,form);
    }

    private static boolean named(Element parent,String tag,String name) {
        return children(parent).stream().anyMatch(e->e.getNodeName().equals(tag) && child(e,"name").equalsIgnoreCase(name));
    }

    private static boolean parentTypeMatchesForRelease(Element parent,Element dest) {
        return parent.getAttribute("xsi:type").equals(dest.getAttribute("xsi:type"));
    }

    private static List<String> sharedOrder(Element parent,Element other) {
        var order=new ArrayList<String>();
        var names=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for(var e:children(other)) if("items".equals(e.getNodeName()))names.add(child(e,"name"));
        for(var e:children(parent)) {
            String name=child(e,"name");
            if("items".equals(e.getNodeName()) && names.contains(name))order.add(name);
        }
        return order;
    }

    static List<Addition> extract(Element base,Element feature,Element target,boolean form) throws Exception {
        Map<String,Element> before=index(base,false), changed=index(feature,false), release=index(target,false);
        List<Addition> result=new ArrayList<>();
        for (var entry:changed.entrySet()) {
            String key=entry.getKey();
            Element parent=entry.getValue(), old=before.get(key), dest=release.get(key);
            if (parent==null || old==null || dest==null) continue;
            boolean orderChecked=false;
            for (Element e:children(parent)) {
                if (!allowed(parent,e,form)) continue;
                String name=child(e,"name"), tag=e.getNodeName();
                if (named(old,tag,name)) continue;
                if(form && tag.equals("items") && !orderChecked) {
                    if(!sharedOrder(parent,dest).equals(sharedOrder(dest,parent)))
                        throw new IOException("Порядок элементов в релизе отличается. Сверьте положение «"+name+"» в EDT.");
                    orderChecked=true;
                }
                var same=children(dest).stream().filter(n->tag.equals(n.getNodeName())
                        && name.equalsIgnoreCase(child(n,"name"))).toList();
                if(!same.isEmpty()) {
                    if(same.size()!=1 || !same.get(0).isEqualNode(e) || !parentTypeMatchesForRelease(parent,dest))
                        throw new IOException("Одноимённый элемент «"+name+"» в релизе отличается. Сверьте его свойства и идентификатор.");
                    parent.removeChild(e);
                    continue;
                }
                validate(e,form);
                if (form) {
                    for (Element nested:all(e)) {
                        String id=child(nested,"id");
                        if (id.isEmpty()) continue;
                        String nestedName=child(nested,"name");
                        for (Element existing:all(target)) {
                            if (!existing.getNodeName().equals(nested.getNodeName())) continue;
                            if (id.equals(child(existing,"id")) || nestedName.equalsIgnoreCase(child(existing,"name")))
                                throw new IOException("Имя или ID уже используется в релизе: "+nestedName);
                        }
                    }
                }
                if (!parentTypeMatchesForRelease(parent,dest))
                    throw new IOException("В релизе изменился тип родителя "+key);
                String anchor="";
                for (Node n=e.getNextSibling();n!=null;n=n.getNextSibling()) {
                    if (!(n instanceof Element sibling)) continue;
                    String next=child(sibling,"name");
                    if (sibling.getNodeName().equals(tag) && (named(old,tag,next) || named(dest,tag,next))) { anchor=next; break; }
                }
                Element fragment=(Element)e.cloneNode(true);
                // xsi:type values can reference prefixes not used as element names.
                for (String prefix:List.of("core","form","xsi","mdclass")) {
                    String uri=e.lookupNamespaceURI(prefix);
                    if (uri!=null) fragment.setAttributeNS("http://www.w3.org/2000/xmlns/","xmlns:"+prefix,uri);
                }
                result.add(new Addition(key,parent.getAttribute("xsi:type"),tag,name,anchor,serialize(fragment),form,
                        all(e).stream().filter(n->!form || !child(n,"id").isBlank()).map(n->child(n,"name"))
                                .filter(n->!n.isBlank()).toList(),
                        form ? FormBindings.handlers(e).stream().map(Element::getTextContent).toList() : List.of()));
                parent.removeChild(e);
            }
        }
        return List.copyOf(result);
    }

    static String serialize(Element node) throws Exception {
        StringWriter out=new StringWriter();
        Transformer transformer=TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION,"yes");
        transformer.setOutputProperty(OutputKeys.INDENT,"yes");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount","2");
        transformer.transform(new DOMSource(node),new StreamResult(out));
        return out.toString().strip();
    }

    static List<Element> all(Element root) {
        var result=new ArrayList<Element>();
        result.add(root);
        NodeList list=root.getElementsByTagName("*");
        for(int i=0;i<list.getLength();i++) result.add((Element)list.item(i));
        return result;
    }

    private static String scopedName(Element element) {
        String tag=element.getNodeName();
        return (Set.of("attributes","formCommands").contains(tag)?tag:"items")+":"+child(element,"name");
    }

    private static void assignIds(Element root,Element fragment,boolean form) throws IOException {
        Set<String> names=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<Integer> ids=new HashSet<>();
        if (form) for(Element existing:all(root)) {
            String id=child(existing,"id");
            if (id.matches("\\d+")) {
                ids.add(Integer.parseInt(id));
                names.add(scopedName(existing));
            }
        }
        int next=1000001;
        for(Element e:all(fragment)) {
            if (form && e.getNodeName().equals("id")) {
                String name=child((Element)e.getParentNode(),"name");
                if (name.isBlank() || !names.add(scopedName((Element)e.getParentNode()))) throw new IOException("Неоднозначное имя элемента формы "+name);
                while(ids.contains(next)) next++;
                e.setTextContent(Integer.toString(next));
                ids.add(next++);
            }
            if (!form) for(String attr:List.of("uuid","typeId","valueTypeId")) {
                if (e.hasAttribute(attr)) e.setAttribute(attr,UUID.randomUUID().toString());
            }
        }
    }

    private static void checkBindings(Element root,Element fragment,List<Addition> changes,Set<String> bindings) throws IOException {
        Set<String> available=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        available.addAll(bindings);
        for(Element e:children(root)) if (e.getNodeName().equals("attributes")) available.add(child(e,"name"));
        for(Addition a:changes) if (a.tag.equals("attributes")) available.add(a.name);
        for(Element e:all(fragment)) {
            if (!e.getNodeName().equals("dataPath")) continue;
            List<Element> path=children(e);
            if (path.size()!=1 || !path.get(0).getNodeName().equals("segments")
                    || !available.contains(path.get(0).getTextContent()))
                throw new IOException("Недоступная привязка формы «"+e.getTextContent().strip()+"». Сначала согласуйте её в EDT.");
        }
    }

    private static Element anchor(Element parent,Addition change) throws IOException {
        List<String> order=change.form ? List.of("items","autoCommandBar","attributes","formCommands","commandInterface","extInfo")
                : List.of("attributes","forms","tabularSections","commands","templates");
        Element fallback=null;
        for(Element e:children(parent)) {
            if (e.getNodeName().equals(change.tag) && child(e,"name").equals(change.anchor) && !change.anchor.isBlank()) return e;
            if (fallback==null && order.indexOf(e.getNodeName())>order.indexOf(change.tag)) fallback=e;
        }
        if (!change.anchor.isBlank() && change.tag.equals("items"))
            throw new IOException("В расширении отсутствует соседний элемент формы "+change.anchor);
        return fallback;
    }

    // Locate the insertion point in the original text. Verify the entire resulting DOM before writing.
    private static int offset(String xml,Element root,Element parent,Element before) throws IOException {
        List<Element> nodes=all(root);
        var tags=Pattern.compile("(?s)<!--.*?-->|<\\?.*?\\?>|<!\\[CDATA\\[.*?]]>|<(/?)([\\w:.-]+)(?:[^>\"']|\"[^\"]*\"|'[^']*')*+>").matcher(xml);
        Deque<Element> stack=new ArrayDeque<>();
        int index=0;
        while(tags.find()) {
            if (tags.group(1)==null) continue;
            boolean close=!tags.group(1).isEmpty();
            Element current=close ? stack.pop() : nodes.get(index++);
            if (!current.getNodeName().equals(tags.group(2))) break;
            if (close && before==null && current==parent || !close && current==before) return tags.start();
            if (!close && !tags.group().endsWith("/>")) stack.push(current);
        }
        throw new IOException("Не найдено место для добавления элемента.");
    }

    static String apply(List<Addition> changes,String xml,String module,String prefixName,Set<String> bindings) throws Exception {
        for(Addition change:changes) {
            Element root=parse(xml);
            Element parent=index(root,true).get(change.parent);
            if (parent==null || !parentTypeMatches(parent,change) || named(parent,change.tag,change.name))
                throw new IOException("Родитель отсутствует, изменён или имя занято: "+change.name);
            if (!change.form && (!"Adopted".equals(child(parent,"objectBelonging"))
                    || parent.getAttribute("extendedConfigurationObject").isBlank()))
                throw new IOException("Не подтверждено заимствование "+change.parent);
            Element fragment=parse(change.xml);
            if (change.form) {
                checkBindings(root,fragment,changes,bindings);
                FormBindings.bind(root,fragment,changes,module,prefixName);
            }
            assignIds(root,fragment,change.form);
            Element before=anchor(parent,change);
            xml=insert(xml,root,parent,before,fragment);
        }
        return xml;
    }

    static String insert(String xml,Element root,Element parent,Element before,Element fragment) throws Exception {
        int at=offset(xml,root,parent,before);
        String prefix=xml.substring(xml.lastIndexOf('\n',at-1)+1,at);
        if (!prefix.isBlank()) prefix="";
        String indent=prefix+(before==null ? "  " : "");
        String newline=xml.contains("\r\n") ? "\r\n" : "\n";
        String insert=serialize(fragment).replace("\r\n","\n").replace("\n",newline+indent);
        String candidate=xml.substring(0,at)+(before==null?"  ":"")+insert+newline+prefix+xml.substring(at);
        parent.insertBefore(root.getOwnerDocument().importNode(fragment,true),before);
        Element saved=parse(candidate);
        normalize(root);
        normalize(saved);
        if (!root.isEqualNode(saved)) throw new IOException("При добавлении "+child(fragment,"name")+" изменились посторонние данные.");
        return candidate;
    }
}
