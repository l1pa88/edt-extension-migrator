package ru.cicd.edt.extensionmigrator;

import java.nio.file.*;
import java.util.*;
import static ru.cicd.edt.extensionmigrator.TransferTest.*;

public class MetadataLinksTest {
    private static String owner(String kind,String name,UUID id,boolean adopted) {
        return "<"+kind+(adopted?" extendedConfigurationObject":" uuid")+"=\""+id+"\"><name>"+name+"</name>"
                +(adopted?"<objectBelonging>Adopted</objectBelonging>":"")+"</"+kind+">";
    }

    private static String apply(PropertyTransfer.Plan plan,String target,MetadataLinks.Files extension) throws Exception {
        if (!plan.available()) throw new AssertionError(plan.reason());
        return PropertyTransfer.apply(plan,target,"","",extension);
    }

    public static void main(String[] args) throws Exception {
        String path="src/Documents/Заказ/Заказ.mdo", form="src/Documents/Заказ/Forms/Форма/Form.form";
        UUID uuid=UUID.randomUUID();
        String base=owner("Document","Заказ",uuid,false);
        String target=owner("Document","Заказ",uuid,true);
        String flag="<attributes uuid=\""+UUID.randomUUID()+"\"><name>Флаг</name><type><types>Boolean</types></type></attributes>";
        for(String kind:List.of("Document","Enum","Catalog")) {
            UUID id=UUID.randomUUID();
            String type=kind+"Ref.Ссылка";
            String next=base.replace("</Document>",flag.replace("Boolean",type)+"</Document>");
            String ref=owner(kind,"Ссылка",id,false);
            var plan=PropertyTransfer.plan(base,next,base,false,path,p->ref,p->ref);
            check(plan.links().references().get(type).equals(id));
            check(MetadataLinks.path(type).equals("src/"+kind+"s/Ссылка/Ссылка.mdo"));
            String collection=kind.toLowerCase(Locale.ROOT)+"s";
            String config="<Configuration><"+collection+">"+kind+".Ссылка</"+collection+"></Configuration>";
            check(apply(plan,target,p->p.endsWith("Configuration.mdo")?config:owner(kind,"Ссылка",id,true)).contains(type));
            reject(()->apply(plan,target,p->p.endsWith("Configuration.mdo")?config:owner(kind,"Ссылка",UUID.randomUUID(),true)));
            reject(()->apply(plan,target,p->p.endsWith("Configuration.mdo")?config:ref));
            reject(()->apply(plan,target,p->owner(kind,"Ссылка",id,true)));
            reject(()->apply(plan,target,p->owner(kind,"Ссылка",UUID.randomUUID(),true)));
            reject(()->apply(plan,target,p->ref));
            reject(()->PropertyTransfer.apply(plan,target));
            check(!PropertyTransfer.plan(base,next,base,false,path,p->ref,
                    p->owner(kind,"Ссылка",UUID.randomUUID(),false)).available());
        }
        check(!MetadataLinks.reference("CatalogRef.../Bad"));
        String original="""
                <form:Form xmlns:form="http://g5.1c.ru/v8/dt/form" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                <attributes><name>Объект</name><id>1</id><main>true</main>
                <valueType><types>DocumentObject.Заказ</types></valueType></attributes></form:Form>
                """;
        String feature=original.replace("</form:Form>",StructureTest.FIELD.replace("Расш_Флаг","Объект.Флаг")+"</form:Form>");
        String withForm=base.replace("</Document>","<forms uuid=\""+UUID.randomUUID()+"\"><name>Форма</name></forms></Document>");
        String changed=withForm.replace("</Document>",flag+"</Document>");
        String extension=target.replace("</Document>",flag+"</Document>");
        var plan=PropertyTransfer.plan(original,feature,original,true,form,
                p->p.equals(path)?changed:feature,p->p.equals(path)?withForm:original);
        check(!PropertyTransfer.plan(original,feature,original,true,form,
                p->p.equals(path)?changed:feature,p->p.equals(path)?base:original).available());
        check(apply(plan,original,p->p.equals(path)?extension:original).contains("Объект.Флаг"));
        reject(()->apply(plan,original,p->p.equals(path)?target:original));
        reject(()->apply(plan,original,p->p.equals(path)?extension.replace("Boolean","String"):original));
        reject(()->apply(plan,original,p->p.equals(path)?extension:original.replace("<id>1","<id>2")));
        reject(()->apply(plan,original.replace("Объект","Другой"),p->p.equals(path)?extension:original));
        if (args.length==6) integration(args);
        System.out.println("MetadataLinksTest OK");
    }

    private static void integration(String[] args) throws Exception {
        Path source=Path.of(args[0]), extension=Path.of(args[1]);
        String owner=args[2], form=args[3], prefix=args[4], ref=args[5];
        String base=Files.readString(source.resolve(owner));
        String attr=StructureTest.ATTRIBUTE.replace("Расш_",prefix);
        String next=base.replace("</mdclass:Document>",attr+attr.replace("dac5b686","faf622a1")
                .replace("Проверка","Ссылка").replace("Boolean",ref)+"</mdclass:Document>");
        String original=Files.readString(source.resolve(form));
        String feature=original.replaceFirst("<items xsi:type=\"form:FormField\">",
                StructureTest.FIELD.replace("Расш_Флаг","Объект."+prefix+"Проверка")+"$0");
        MetadataLinks.Files read=p->Files.readString(source.resolve(p));
        MetadataLinks.Files edited=p->p.equals(owner)?next:p.equals(form)?feature:read.read(p);
        MetadataLinks.Files saved=p->Files.readString(extension.resolve(p));
        var metadata=PropertyTransfer.plan(base,next,base,false,owner,edited,read);
        var layout=PropertyTransfer.plan(original,feature,original,true,form,edited,read);
        reject(()->apply(layout,saved.read(form),saved));
        Files.writeString(extension.resolve(owner),apply(metadata,saved.read(owner),saved));
        Files.writeString(extension.resolve(form),apply(layout,saved.read(form),saved));
    }
}
