package ru.cicd.edt.extensionmigrator;

import java.nio.file.*;
import java.util.*;
import static ru.cicd.edt.extensionmigrator.TransferTest.*;

public class StructureTest {
    static final String ATTRIBUTE="""
            <attributes uuid="dac5b686-f6bb-48ce-8c76-525676180bdf">
              <name>Расш_Проверка</name>
              <synonym><key>ru</key><value>Проверка</value></synonym>
              <type><types>Boolean</types></type>
              <minValue xsi:type="core:UndefinedValue"/>
              <maxValue xsi:type="core:UndefinedValue"/>
              <fillValue xsi:type="core:UndefinedValue"/>
              <fullTextSearch>Use</fullTextSearch>
              <dataHistory>Use</dataHistory>
            </attributes>
            """;
    private static final String SECTION="""
            <tabularSections uuid="47fde008-da5a-45b7-8fa4-b5d322908971">
              <producedTypes>
                <objectType typeId="18f2aa3e-bae1-4708-ab2b-903628495862" valueTypeId="0be9fcc8-5ae5-4afe-b644-714f768bfa95"/>
                <rowType typeId="136472ce-2eb1-4cc7-935b-e00272109d29" valueTypeId="77951655-32b9-40d0-9726-983a2df6ec3a"/>
              </producedTypes>
              <name>Расш_Проверки</name>
              <synonym><key>ru</key><value>Проверки</value></synonym>
            """+ATTRIBUTE.replace("dac5b686","15c5b686")+"</tabularSections>\n";
    static final String FIELD="""
            <items xsi:type="form:FormField">
              <name>Расш_Поле</name>
              <id>42350</id>
              <visible>true</visible>
              <enabled>true</enabled>
              <userVisible><common>true</common></userVisible>
              <dataPath xsi:type="form:DataPath"><segments>Расш_Флаг</segments></dataPath>
              <type>CheckBoxField</type>
              <showInHeader>true</showInHeader>
              <headerHorizontalAlign>Left</headerHorizontalAlign>
              <showInFooter>true</showInFooter>
              <extInfo xsi:type="form:CheckBoxFieldExtInfo"/>
            </items>
            """;
    static final String FORM_ATTRIBUTE="""
            <attributes>
              <name>Расш_Флаг</name>
              <title><key>ru</key><value>Проверка</value></title>
              <id>42351</id>
              <valueType><types>Boolean</types></valueType>
              <view><common>true</common></view>
              <edit><common>true</common></edit>
            </attributes>
            """;
    private static String apply(String base,String source,String extension,boolean form) throws Exception {
        var plan=PropertyTransfer.plan(base,source,base,form);
        if(!plan.available()) throw new AssertionError(plan.reason());
        return PropertyTransfer.apply(plan,extension);
    }

    public static void main(String[] args) throws Exception {
        String ns=" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:core=\"http://g5.1c.ru/v8/dt/mcore\"";
        String base="<Document"+ns+" uuid=\"base\"><name>Заказ</name></Document>";
        String target=base.replace("uuid=\"base\"","uuid=\"own\" extendedConfigurationObject=\"base\"")
                .replace("</Document>","<objectBelonging>Adopted</objectBelonging></Document>");
        String feature=base.replace("</Document>",ATTRIBUTE+SECTION+"</Document>");
        String applied=apply(base,feature,target,false);
        check(applied.contains("Расш_Проверки") && !applied.contains("dac5b686") && !applied.contains("18f2aa3e"));
        reject(()->apply(base,feature,applied,false));
        reject(()->apply(base,feature,target.replace("Adopted","Own"),false));
        check(!PropertyTransfer.plan(base,feature.replace("Boolean","CatalogRef.Номенклатура"),base,false).available());
        check(!PropertyTransfer.plan(base,feature.replace("Заказ","Договор"),base,false).available());
        String form="<Form"+ns+" xmlns:form=\"http://g5.1c.ru/v8/dt/form\"><items xsi:type=\"form:FormGroup\"><name>Группа</name><id>1000001</id></items></Form>";
        String next=form.replace("</items>",FIELD+"</items>").replace("</Form>",FORM_ATTRIBUTE+"</Form>");
        String result=apply(form,next,form,true);
        var items=MetadataReview.build(PropertyTransfer.plan(form,next,form,true),form,"Расш_");
        check(items.toString().contains("Путь к данным") && items.toString().contains("Расш_Флаг"));
        check(PropertyTransfer.plan(form,next,next,true).included());
        var already=PropertyTransfer.plan(base,feature,base.replace("</Document>",ATTRIBUTE+"</Document>"),false);
        check(already.available() && already.additions().size()==1 && already.additions().get(0).tag().equals("tabularSections"));
        String second=FIELD.replace("Расш_Поле","Расш_Второе").replace("42350","42355");
        String mixed=next.replace(FIELD,second+FIELD);
        var one=PropertyTransfer.plan(form,mixed,next,true);
        check(one.available() && one.additions().size()==1 && one.additions().get(0).anchor().equals("Расш_Поле"));
        String combined=PropertyTransfer.apply(one,next);
        check(combined.indexOf("Расш_Второе")<combined.indexOf("Расш_Поле"));
        reject(()->MetadataReview.verifyTarget(one,combined));
        check(!PropertyTransfer.plan(form,mixed,next.replace("42350","47111"),true).available());
        String hint=form.replace("</items>","<showTitle>true</showTitle><toolTip><key>ru</key><value>До</value></toolTip></items>");
        String updated=hint.replace(">До<",">После<").replace(">true<",">false<");
        var props=PropertyTransfer.plan(hint,updated,hint,true);
        check(props.available() && props.edits().size()==2 && PropertyTransfer.apply(props,hint).equals(updated));
        check(MetadataReview.build(props,hint,"").get(0).name().contains("Показывать заголовок"));
        check(PropertyTransfer.plan(hint,updated,hint.replace(">До<",">Третье<"),true).reason().contains("Третье"));
        check(result.contains("1000002") && result.contains("1000003"));
        reject(()->apply(form,next,form.replace("Группа","Группа2"),true));
        reject(()->apply(form,next.replace("Расш_Флаг</segments>","НетПоля</segments>"),form,true));
        check(!PropertyTransfer.plan(form,next.replace("</items>","<handlers/></items>"),form,true).available());
        reject(()->apply(form,next,form.replace("form:FormGroup","form:FormField"),true));
        String id=UUID.randomUUID().toString();
        String owner="<Document><forms uuid=\""+id+"\"><name>Форма</name></forms></Document>";
        check(StructureTransfer.formUuid(owner,"Форма",false).toString().equals(id));
        reject(()->StructureTransfer.formUuid(owner,"Другая",false));
        reject(()->StructureTransfer.formUuid(owner,"Форма",true));
        String adopted=owner.replace("uuid=","extendedConfigurationObject=")
                .replace("</forms>","<objectBelonging>Adopted</objectBelonging></forms>");
        check(StructureTransfer.formUuid(adopted,"Форма",true).toString().equals(id));
        reject(()->StructureTransfer.formUuid(adopted.replace("</forms>","</forms><forms><name>Форма</name></forms>"),"Форма",true));
        var graph=new LinkedHashMap<String,List<String>>();
        var names=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        names.add("Расш_Флаг");
        var sources=Map.of("A/Module.bsl","расш_флаг = Истина;", "B/Module.bsl","Расш_Флаг = Ложь;",
                "A/Other.bsl","// Расш_Флаг");
        Dependencies.linkStructure(graph,"A/Form.form",names,sources);
        check(graph.size()==1);
        reject(()->Dependencies.order(graph,Set.of("A/Module.bsl"),Set.of()));
        check(Dependencies.order(graph,Set.of("A/Module.bsl","A/Form.form"),Set.of())
                .equals(List.of("A/Form.form","A/Module.bsl")));
        check(!PropertyTransfer.plan(form,next,form.replace("1000001","42350"),true).available());
        check(!PropertyTransfer.plan(base,feature,feature,false).available());
        check(PropertyTransfer.plan(base,feature,base,false).description().contains("Заказ"));
        check(PropertyTransfer.plan(base,feature,base,false).description("Другой_").contains("без префикса"));
        check(!PropertyTransfer.plan(base,feature,base,false).description("Расш_").contains("без префикса"));
        if (args.length==4) {
            String prefix=System.getProperty("test.prefix","Расш_");
            String mdo=Files.readString(Path.of(args[0])), original=Files.readString(Path.of(args[1]));
            String withMetadata=mdo.replace("</mdclass:Document>",(ATTRIBUTE+SECTION).replace("Расш_",prefix)+"</mdclass:Document>");
            String withForm=original.replaceFirst("<items xsi:type=\"form:FormField\">",FIELD+"$0")
                    .replace("</form:Form>",FORM_ATTRIBUTE+"</form:Form>");
            Path a=Path.of(args[2]),b=Path.of(args[3]);
            String metadata=apply(mdo,withMetadata,Files.readString(a),false);
            String layout=apply(original,withForm,Files.readString(b),true);
            check(layout.contains("Расш_Поле"));
            Files.writeString(a,metadata);
            Files.writeString(b,layout);
        }
        System.out.println("StructureTest OK");
    }
}
