package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import org.eclipse.core.resources.IFile;
import static ru.cicd.edt.extensionmigrator.TransferTest.*;

public class ReviewTest {
    private static final class Resource {
        byte[] content="\ufeffИсходный".getBytes(StandardCharsets.UTF_8);
        boolean fail;
        IFile file=(IFile)Proxy.newProxyInstance(IFile.class.getClassLoader(),new Class<?>[]{IFile.class},
                (proxy,method,args)->switch(method.getName()) {
                    case "getCharset" -> "UTF-8";
                    case "isReadOnly" -> false;
                    case "exists","isSynchronized" -> true;
                    case "getContents" -> new ByteArrayInputStream(content);
                    case "getProjectRelativePath" -> null;
                    case "setContents" -> {
                        if (fail) throw new IllegalStateException("Отказ записи");
                        content=((InputStream)args[0]).readAllBytes();
                        yield null;
                    }
                    default -> throw new AssertionError(method.getName());
                });
        String text() { return new String(content,StandardCharsets.UTF_8); }
    }

    private static String role(String value) {
        return "<Rights><setForNewObjects>false</setForNewObjects><object><name>Document.Заявка</name>"
                +"<right><name>Read</name><value>"+value+"</value></right></object></Rights>";
    }

    public static void main(String[] args) throws Exception {
        check(RightsReview.role("src/Roles/Просмотр/Rights.rights"));
        String report=RightsReview.describe(role("true"),role("false"),role("true"));
        check(report.contains("Чтение") && report.contains("проверить перенос"));
        check(RightsReview.describe(role("false"),role("true"),role("true")).contains("совпадает с релизом"));
        check(RightsReview.describe(role("false"),role("true"),null).contains("конфликт"));
        check(RightsReview.describe(null,role("true").replace("</right>","<restriction/></right>"),null)
                .contains("ограничения доступа"));
        check(RightsReview.describe(role("true"),null,role("true")).contains("не задано"));
        check(RightsReview.describe(role("true"),role("maybe"),role("true")).contains("Сверьте права"));
        Resource form=new Resource(), base=new Resource();
        var pair=new FormPair(FormPair.Revision.capture(form.file,"Исходный","Форма"),
                FormPair.Revision.capture(base.file,"Исходный","Снимок"));
        form.fail=true;
        boolean failed=false;
        try { pair.writePair(false); } catch(IllegalStateException ex) {failed=true;}
        check(failed && form.text().equals("\ufeffИсходный") && form.text().equals(base.text()));
        form.fail=false;
        pair.writePair(false);
        check(form.text().equals("\ufeffФорма") && base.text().equals("\ufeffСнимок"));
        form.fail=true;
        failed=false;
        try { pair.writePair(true); } catch(IllegalStateException ex) {failed=true;}
        check(failed && form.text().equals("\ufeffФорма") && base.text().equals("\ufeffСнимок"));
        form.fail=false;
        pair.writePair(true);
        check(form.text().equals("\ufeffИсходный") && form.text().equals(base.text()));
        base.content=new byte[]{42};
        reject(()->pair.writePair(false));
        check(form.text().equals("\ufeffИсходный") && base.content[0]==42);
        System.out.println("ReviewTest OK");
    }
}
