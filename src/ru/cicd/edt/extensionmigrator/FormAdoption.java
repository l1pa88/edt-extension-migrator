package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import org.w3c.dom.Element;
import static ru.cicd.edt.extensionmigrator.PropertyTransfer.*;
import static ru.cicd.edt.extensionmigrator.StructureTransfer.*;

/** Both projections of an adopted form must describe the same main attribute. */
final class FormAdoption {
    record Result(String form,String snapshotPath,String snapshot) {
        boolean paired() { return snapshot!=null; }
    }

    private static boolean present(Element root,Element attr) throws IOException {
        boolean found=false;
        for (Element existing:children(root)) {
            if (!"attributes".equals(existing.getNodeName())) continue;
            boolean same=child(existing,"name").equalsIgnoreCase(child(attr,"name"));
            if (same || child(existing,"id").equals(child(attr,"id")) || "true".equals(child(existing,"main"))) {
                if (found || !same || !"true".equals(child(existing,"main"))
                        || !child(existing,"id").equals(child(attr,"id")))
                    throw new IOException("Конфликт имени, ID или основного реквизита формы. Сверьте форму в EDT.");
                found=true;
            }
        }
        return found;
    }

    private static String add(String xml,Element attr) throws Exception {
        Element root=parse(xml);
        if (!"Form".equals(root.getLocalName())) throw new IOException("Неверный формат формы.");
        Element before=children(root).stream().filter(e->Set.of("attributes","formCommands","commandInterface","extInfo")
                .contains(e.getNodeName())).findFirst().orElse(null);
        return insert(xml,root,root,before,attr);
    }

    static Result prepare(Plan plan,String xml,String module,String prefix,MetadataLinks.Files files) throws Exception {
        if (plan.links().bindings().isEmpty())
            return new Result(apply(plan,xml,module,prefix,files),null,null);
        var binding=plan.links().bindings().get(0);
        String path=plan.relative().substring(0,plan.relative().lastIndexOf('/')+1)+"BaseForm/Form.form";
        String base=files.read(path);
        Element attr=parse(binding.primaryXml());
        if (!child(attr,"id").matches("[1-9][0-9]*"))
            throw new IOException("Нет корректного ID основного реквизита.");
        boolean present=present(parse(xml),attr);
        if (present!=present(parse(base),attr))
            throw new IOException("Основной реквизит заимствован только в одном из файлов формы. Сверьте форму в EDT.");
        for (var link:plan.links().bindings())
            if (!binding.primaryXml().equals(link.primaryXml()))
                throw new IOException("Ожидался один основной реквизит формы.");
        if (present) return new Result(apply(plan,xml,module,prefix,files),null,null);
        // Keep identity and type from the release. Usage paths and titles belong to the main configuration.
        for (Element e:children(attr)) {
            if (Set.of("name","id","valueType","main","savedData").contains(e.getNodeName())) continue;
            if (Set.of("view","edit").contains(e.getNodeName()) && children(e).size()==1
                    && "true".equals(child(e,"common"))) continue;
            if (Set.of("title","notDefaultUseAlwaysAttributes").contains(e.getNodeName())) attr.removeChild(e);
            else throw new IOException("Свойство основного реквизита требует заимствования в EDT: "+e.getNodeName());
        }
        String adopted=add(base,attr);
        String updated=apply(plan,add(xml,attr),module,prefix,p->p.equals(path)?adopted:files.read(p));
        return new Result(updated,path,adopted);
    }
}
