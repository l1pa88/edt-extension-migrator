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
        String empty=original.replaceAll("(?s)<attributes>.*?</attributes>","");
        var adopted=FormAdoption.prepare(plan,empty,"","",p->p.equals(path)?extension:empty);
        check(adopted.paired() && adopted.snapshot().contains("<main>true</main>") && adopted.form().contains("Объект.Флаг"));
        check(!FormAdoption.prepare(plan,original,"","",p->p.equals(path)?extension:original).paired());
        reject(()->FormAdoption.prepare(plan,empty,"","",p->p.equals(path)?extension:original));
        reject(()->FormAdoption.prepare(plan,empty.replace("</form:Form>","<attributes><id>1</id><name>Х</name></attributes></form:Form>"),
                "","",p->p.equals(path)?extension:empty));
        String compound=changed.replace("<types>Boolean</types>","<types>Number</types><types>String</types>");
        check(!PropertyTransfer.plan(withForm,compound,withForm,false).available());
        compound=compound.replace("</type>","<numberQualifiers><precision>10</precision></numberQualifiers><stringQualifiers/></type>");
        check(!PropertyTransfer.plan(withForm,compound,withForm,false).available());
        compound=compound.replace("<stringQualifiers/>","<stringQualifiers><length>60</length></stringQualifiers>");
        check(PropertyTransfer.plan(withForm,compound,withForm,false).available());
        check(!PropertyTransfer.plan(withForm,compound.replace("String","Number"),withForm,false).available());
        check(!PropertyTransfer.plan(withForm,compound.replace("String","Unknown"),withForm,false).available());
        String table="<items xsi:type=\"form:Table\"><name>Товары</name><id>10</id>"
                +"<dataPath><segments>Объект.Строки</segments></dataPath></items>";
        String tabForm=original.replace("</form:Form>",table+"</form:Form>");
        String newForm=tabForm.replace("</items>",StructureTest.FIELD.replace("Расш_Флаг","Объект.Строки.Флаг")+"</items>");
        String section="<tabularSections uuid=\""+UUID.randomUUID()+"\"><name>Строки</name></tabularSections>";
        String tabBase=withForm.replace("</Document>",section+"</Document>");
        String tabFeature=tabBase.replace("</tabularSections>",flag+"</tabularSections>");
        String tabTarget=target.replace("</Document>",section.replace("uuid=","extendedConfigurationObject=")
                .replace("</tabularSections>","<objectBelonging>Adopted</objectBelonging>"+flag+"</tabularSections>")+"</Document>");
        var column=PropertyTransfer.plan(tabForm,newForm,tabForm,true,form,
                p->p.equals(path)?tabFeature:newForm,p->p.equals(path)?tabBase:tabForm);
        check(apply(column,tabForm,p->p.equals(path)?tabTarget:tabForm).contains("Объект.Строки.Флаг"));
        reject(()->apply(column,tabForm,p->p.equals(path)?tabTarget.replace("Строки","Платежи"):tabForm));
        reject(()->apply(column,tabForm.replace("Объект.Строки","Объект.Другое"),p->p.equals(path)?tabTarget:tabForm));
        check(!PropertyTransfer.plan(tabForm,newForm,tabForm,true,form,
                p->p.equals(path)?tabFeature:newForm,p->p.equals(path)?tabBase:tabForm.replace("Объект.Строки","Объект.Другое")).available());
        if (args.length>=6) integration(args);
        System.out.println("MetadataLinksTest OK");
    }

    private static void integration(String[] args) throws Exception {
        Path source=Path.of(args[0]), extension=Path.of(args[1]);
        String owner=args[2], form=args[3], prefix=args[4], ref=args[5];
        String base=Files.readString(source.resolve(owner));
        String attr=StructureTest.ATTRIBUTE.replace("Расш_",prefix);
        String next=base.replace("</mdclass:Document>",attr+attr.replace("dac5b686","faf622a1")
                .replace("Проверка","Ссылка").replace("Boolean",args.length==7?ref+"</types><types>String":ref)+"</mdclass:Document>");
        String original=Files.readString(source.resolve(form));
        String feature=original.replaceFirst("<items xsi:type=\"form:FormField\">",
                StructureTest.FIELD.replace("Расш_Флаг","Объект."+prefix+"Проверка")+"$0");
        boolean column=args.length==7;
        if (column) {
            String section=args[6];
            next=next.replace("<types>"+ref+"</types><types>String</types>","<types>"+ref+"</types><types>String</types><stringQualifiers><length>60</length></stringQualifiers>");
            String added=attr.replace("dac5b686","edb93270").replace("Проверка","Пометка");
            next=next.replaceFirst("</tabularSections>",added+"$0");
            String field=StructureTest.FIELD.replace("Расш_Флаг","Объект."+section+"."+prefix+"Пометка")
                    .replace("Расш_Поле","Расш_Колонка").replace("42350","42355");
            int at=feature.indexOf("<items xsi:type=\"form:FormField\">",feature.indexOf("<items xsi:type=\"form:Table\">"));
            feature=feature.substring(0,at)+field+feature.substring(at);
        }
        String finalNext=next, finalFeature=feature;
        MetadataLinks.Files read=p->Files.readString(source.resolve(p));
        MetadataLinks.Files edited=p->p.equals(owner)?finalNext:p.equals(form)?finalFeature:read.read(p);
        MetadataLinks.Files saved=p->Files.readString(extension.resolve(p));
        var metadata=PropertyTransfer.plan(base,next,base,false,owner,edited,read);
        var layout=PropertyTransfer.plan(original,feature,original,true,form,edited,read);
        reject(()->apply(layout,saved.read(form),saved));
        Files.writeString(extension.resolve(owner),apply(metadata,saved.read(owner),saved));
        if (!layout.available()) throw new AssertionError(layout.reason());
        var result=FormAdoption.prepare(layout,saved.read(form),"","",saved);
        if (column) check(result.paired() && result.form().contains("."+prefix+"Пометка"));
        if (result.paired()) Files.writeString(extension.resolve(result.snapshotPath()),result.snapshot());
        Files.writeString(extension.resolve(form),result.form());
    }
}
