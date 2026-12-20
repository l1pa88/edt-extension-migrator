package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import org.w3c.dom.Element;
import static ru.cicd.edt.extensionmigrator.PropertyTransfer.child;
import static ru.cicd.edt.extensionmigrator.StructureTransfer.children;

/** Only direct client procedures with one argument can serve these two events. */
final class FormBindings {
    private static final String ID="[\\p{L}_][\\p{L}\\p{N}_]*";
    private static Element single(Element parent,String tag) throws IOException {
        var found=children(parent).stream().filter(e->tag.equals(e.getNodeName())).toList();
        if (found.size()!=1) throw new IOException("Ожидался один узел "+tag+" у "+child(parent,"name"));
        return found.get(0);
    }

    static List<Element> handlers(Element fragment) throws IOException {
        List<Element> names=new ArrayList<>();
        for (Element node:StructureTransfer.all(fragment)) {
            switch(node.getNodeName()) {
                case "formCommands" -> {
                    Element action=single(node,"action");
                    Element handler=single(action,"handler");
                    if (!"form:FormCommandHandlerContainer".equals(action.getAttribute("xsi:type"))
                            || children(action).size()!=1 || children(handler).size()!=1)
                        throw new IOException("Сложное действие команды требует настройки в EDT.");
                    names.add(single(handler,"name"));
                }
                case "action" -> {
                    if (node.getParentNode()!=fragment || !"formCommands".equals(fragment.getNodeName()))
                        throw new IOException("Неизвестный тип действия формы.");
                }
                case "handlers" -> {
                    Element field=(Element)node.getParentNode();
                    if (!"form:FormField".equals(field.getAttribute("xsi:type"))
                            || !"OnChange".equals(child(node,"event")) || children(node).size()!=2
                            || single(field,"handlers")!=node)
                        throw new IOException("Автоматически поддерживается только ПриИзменении нового поля.");
                    names.add(single(node,"name"));
                }
                case "items" -> {
                    if ("form:Button".equals(node.getAttribute("xsi:type"))) {
                        String command=single(node,"commandName").getTextContent();
                        if (!command.matches("Form\\.Command\\."+ID))
                            throw new IOException("Кнопка должна ссылаться на команду формы: "+command);
                    }
                }
                case "commandName" -> {
                    if (!"form:Button".equals(((Element)node.getParentNode()).getAttribute("xsi:type")))
                        throw new IOException("Команда вне кнопки требует проверки в EDT.");
                }
            }
        }
        for (Element name:names) if (!name.getTextContent().matches(ID))
            throw new IOException("Некорректное имя обработчика формы.");
        return names;
    }

    static String target(String name,String prefix) {
        return name.regionMatches(true,0,prefix,0,prefix.length()) ? name : prefix+name;
    }

    private static boolean unconditional(String text,int offset) {
        int depth=0;
        String previous="";
        for(String line:text.substring(0,offset).lines().toList()) {
            String token=line.strip().toLowerCase(Locale.ROOT);
            if (token.isEmpty() || token.startsWith("//")) continue;
            if (token.matches("#(?:если|if)\\b.*")) depth++;
            if (token.matches("#(?:конецесли|endif)\\b.*")) depth--;
            previous=token;
        }
        return depth==0 && !previous.startsWith("&");
    }

    static void bind(Element root,Element fragment,List<StructureTransfer.Addition> changes,
            String module,String prefix) throws IOException {
        var bindings=handlers(fragment);
        for (Element node:StructureTransfer.all(fragment)) {
            if (!node.getNodeName().equals("commandName")) continue;
            String name=node.getTextContent().substring("Form.Command.".length());
            long count=children(root).stream().filter(e->"formCommands".equals(e.getNodeName())
                    && name.equals(child(e,"name"))).count();
            boolean planned=changes.stream().anyMatch(a->a.tag().equals("formCommands") && a.name().equals(name));
            if (count>1 || count==0 && !planned) throw new IOException("Не найдена однозначная команда формы "+name);
        }
        if (bindings.isEmpty()) return;
        String text=BslChecks.project(module.replaceFirst("^\ufeff",""),true);
        BslChecks.methods(text);
        for (Element handler:bindings) {
            if (prefix.isBlank()) throw new IOException("Не определён префикс расширения для обработчика.");
            String name=target(handler.getTextContent(),prefix);
            String head="\\h*Процедура\\h+"+Pattern.quote(name)+"\\h*\\(";
            var declaration=Pattern.compile("(?imu)^\\h*(?:Асинх\\h+)?(?:Процедура|Функция)\\h+"
                    +Pattern.quote(name)+"\\h*\\(");
            var signature=Pattern.compile("(?imu)^\\h*&НаКлиенте\\h*(?://[^\\r\\n]*)?\\R"
                    +head+"\\s*(?:Знач\\s+)?"+ID+"\\s*\\)\\h*(?://[^\\r\\n]*)?$");
            var match=signature.matcher(text);
            if (declaration.matcher(text).results().count()!=1 || !match.find() || !unconditional(text,match.start())
                    || !Pattern.compile("(?imu)^\\h*КонецПроцедуры\\b").matcher(text).find(match.end()))
                throw new IOException("Сначала перенесите в модуль формы клиентскую процедуру "+name
                        +" с одним параметром. Проверьте директиву &НаКлиенте и отсутствие дублей.");
            handler.setTextContent(name);
        }
    }
}
