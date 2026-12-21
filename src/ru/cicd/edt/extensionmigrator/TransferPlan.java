package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import java.util.regex.*;
import static ru.cicd.edt.extensionmigrator.AnalyzeBranchChangesHandler.*;
import static ru.cicd.edt.extensionmigrator.AnalyzeBranchChangesHandler.MigrationEngine.*;
import ru.cicd.edt.extensionmigrator.BslMethodAnalyzer.MethodChange;

/** Session choices are independent of SWT rows. Only selected methods enter draft generation. */
final class TransferPlan {
    enum Status {
        READY("Готово"), REVIEW("Требуется проверка"), CONFLICT("Конфликт"), BLOCKED("Перенос невозможен");
        final String label;
        Status(String label){this.label=label;}
    }
    static final class Item {
        final Status status;
        final String reason;
        final Change file;
        final MethodChange method;
        final List<String> options;
        final String note;
        boolean checked;
        String choice;
        Item(Change file,MethodChange method,List<String> options,String note) {
            this(file,method,options,note,Assessment.ready());
        }
        Item(Change file,MethodChange method,List<String> options,String note,Assessment check) {
            status=file.conflict()?Status.CONFLICT:options.isEmpty()?Status.BLOCKED:
                    check.verdict()==Verdict.REVIEW?Status.REVIEW:Status.READY;
            reason=check.reason().strip();
            this.file=file; this.method=method; this.options=List.copyOf(options); this.note=note;
            checked=!options.isEmpty();
            choice=checked?options.get(0):"Вручную";
        }
        String label() {return method==null?module(file.path()):method.name();}
        String key() {return file.path()+"\n"+(method==null?"":method.name());}
        String name() {return String.join(" / ",parents(file.path()))+" / "+label();}
    }

    static String module(String path) {
        if (path.endsWith("ObjectModule.bsl")) return "Модуль объекта";
        if (path.endsWith("ManagerModule.bsl")) return "Модуль менеджера";
        if (path.endsWith("Form.form")) return "Элементы формы";
        if (path.endsWith(".mdo")) return "Метаданные";
        if (RightsReview.role(path)) return "Права роли";
        if (path.endsWith("Module.bsl")) return path.contains("/Forms/")?"Модуль формы":"Модуль";
        return path.substring(path.lastIndexOf('/')+1);
    }
    static List<String> parents(String path) {
        int start=path.indexOf("/src/");
        String local=start<0?path.replaceFirst("^src/",""):path.substring(start+5);
        var parts=local.split("/");
        String group=switch(parts[0]) {
            case "Documents" -> "Документы";
            case "CommonModules" -> "Общие модули";
            case "Catalogs" -> "Справочники";
            case "DataProcessors" -> "Обработки";
            case "Reports" -> "Отчёты";
            case "InformationRegisters" -> "Регистры сведений";
            case "AccumulationRegisters" -> "Регистры накопления";
            case "Roles" -> "Роли";
            case "Enums" -> "Перечисления";
            case "CommonForms" -> "Общие формы";
            default -> parts[0];
        };
        List<String> result=new ArrayList<>(List.of(group));
        for (int i=1;i<parts.length-1;i++) if (!parts[i].equals("Forms")) result.add(parts[i]);
        return result;
    }

    static List<String> options(MethodChange m,String marker) {
        if (LocalMethods.eligible(m)) return List.of("Новый метод");
        var values=new ArrayList<String>();
        if (m.recommendation().startsWith("Добавлен только префикс/суффикс тела:"))
            values.add(m.recommendation().contains("&Перед")?"Перед":"После");
        if (!hasPreprocessorStructure(m.sourceText()) && !renderChangeControlMethod(m,marker).isBlank())
            values.add("ИзменениеИКонтроль");
        if (!renderInsteadMethod(m).isBlank()) values.add("Вместо");
        return values;
    }

    final List<Item> items=new ArrayList<>();
    final Map<String,Change> files=new LinkedHashMap<>();
    final List<Change> included=new ArrayList<>();
    final List<Change> declined=new ArrayList<>();
    boolean complete() {return (!included.isEmpty() || !declined.isEmpty()) && items.isEmpty();}
    final List<Change> links=new ArrayList<>();
    TransferPlan(MigrationEngine engine) {
        for(var c:engine.changes) {
            files.put(c.path(),c);
            if(c.declined()){declined.add(c);continue;}
            if (c.included()) {included.add(c);continue;}
            if ("Связь".equals(c.status())) {links.add(c);continue;}
            boolean allowed=(isAdoptableMissing(c)||c.modelState().contains("найден в расширении:"))
                    && !c.modelState().contains("недоступен для расширения") && !c.path().contains("/Roles/");
            String note=(c.dependencies().isBlank()?"":c.dependencies()+"\n")+c.modelState();
            if (c.changedMethods().isEmpty()) {
                boolean metadata=allowed && c.properties()!=null && c.properties().available();
                String info=c.properties()!=null?c.properties().description(engine.handlerPrefix):c.methodAnalysis();
                items.add(new Item(c,null,metadata?List.of("Перенос XML"):List.of(),info+"\n"+note));
            } else {
                for(var m:c.changedMethods()) {
                    var check=engine.taskMarker()==null?Assessment.blocked("Не определён номер задачи AFLT."):
                            engine.handlerPrefix.isBlank()?Assessment.blocked("Не определён префикс расширения."):assess(c,m);
                    var choices=check.verdict()==Verdict.BLOCKED?List.<String>of():options(m,engine.taskMarker());
                    if(choices.isEmpty() && check.verdict()!=Verdict.BLOCKED)
                        check=Assessment.blocked("Не удалось сформировать ни один вариант перехвата.");
                    String recommendation=m.recommendation().replace(" Резервное сопоставление по границам BSL; проверьте метод вручную.","");
                    items.add(new Item(c,m,choices,recommendation+"\n"+note
                            +(choices.isEmpty() || check.verdict()==Verdict.REVIEW?"\n"+c.methodAnalysis():""),check));
                }
            }
        }
    }

    static String explain(Item i) {
        if(i.method==null || i.options.isEmpty())return "";
        String warning=i.status==Status.REVIEW?i.reason+"\nНа шаге согласования сверьте сигнатуру, директивы и тело метода с релизом.\n\n":"";
        String reason=switch(i.choice) {
            case "Перед" -> "Добавленные операторы выполнятся до исходного метода.";
            case "После" -> "Добавленные операторы выполнятся после исходного метода.";
            case "ИзменениеИКонтроль" -> "Изменённые строки будут выделены вставками и удалениями. При обновлении релиза потребуется сверка контролируемого кода.";
            case "Вместо" -> "Расширение заменит весь метод. При обновлении релиза проверьте, что новые правки основной конфигурации сохранены.";
            default -> "Метод добавлен в задаче. Проверьте вызовы и зависимости.";
        };
        return warning+(i.options.get(0).equals(i.choice)?"Рекомендовано":"Выбрано вручную")+" · "+i.choice+"\n"+reason+"\n\n";
    }

    static String guidance(Item i) {
        if(!i.reason.isBlank())return i.reason+" Проверьте метод в EDT и обновите план.";
        var c=i.file;
        String analysis=Objects.toString(c.methodAnalysis(),"");
        if (analysis.startsWith("Трёхстороннее слияние конфликтует"))
            return "Задача и релиз меняют одни и те же строки. Нажмите «Разрешить пересечения…». Выберите вариант для каждого участка и пересчитайте план.";
        if (analysis.startsWith("AST-анализ BSL недоступен"))
            return analysis+"\nПроверьте синтаксис модуля и условия компиляции в EDT. После исправления обновите список на первом шаге и повторите анализ.";
        if(c.properties()!=null && !c.properties().reason().isBlank())return c.properties().reason();
        if (c.path().contains("/Roles/")) return "Права автоматически не меняются. Сверьте изменения роли с правами релиза в EDT.";
        if (c.modelUuid()==null || !(isAdoptableMissing(c)||c.modelState().contains("найден в расширении:")))
            return "EDT не подтвердила доступность объекта. Проверьте проект расширения и заимствование объекта в EDT. Вернитесь на первый шаг и обновите список.";
        if (c.modelState().contains("недоступен для расширения"))
            return "Объект недоступен для расширения. Проверьте ограничения платформы и режим совместимости.";
        if (i.method!=null) return "Не удалось подобрать безопасный перехват. "+i.method.recommendation()
                +" Сверьте сигнатуру и условия компиляции с релизом. Перенесите метод отдельно в EDT.";
        return "Мастер не сформировал черновик. Сверьте изменения ниже с основной конфигурацией и внесите нужные правки отдельно в EDT.";
    }

    List<Item> selected(String path) {
        return items.stream().filter(i->i.checked && i.file.path().equals(path)).toList();
    }

    List<String> order() throws IOException {
        Set<String> selected=new LinkedHashSet<>();
        for (var item:items) if (item.checked) selected.add(item.file.path());
        if (selected.isEmpty()) throw new IOException("Отметьте хотя бы один метод или файл метаданных.");
        for(String path:selected) {
            var methods=selected(path);
            for(var item:items) if (!item.checked && item.file.path().equals(path) && item.method!=null
                    && LocalMethods.eligible(item.method)) {
                var call=Pattern.compile("(?iu)(?<![.\\p{L}\\p{N}_])"+Pattern.quote(item.method.name())+"\\s*\\(");
                for(var m:methods) if (m.method!=null && call.matcher(m.method.sourceText()).find())
                    throw new IOException("Метод "+m.label()+" вызывает новый метод "+item.label()+". Отметьте оба.");
            }
        }
        Map<String,List<MethodChange>> methods=new LinkedHashMap<>();
        for(String path:selected) methods.put(path,selected(path).stream()
                .map(item->item.method).filter(Objects::nonNull).toList());
        return Dependencies.order(MigrationEngine.dependencies(List.copyOf(files.values()),methods),selected,Set.of());
    }

    static String signature(List<Item> items) {
        return items.stream().map(i->i.key()+"="+i.choice).collect(java.util.stream.Collectors.joining("\n"));
    }

    static String diff(String patch) {
        var out=new StringBuilder();
        var range=Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*");
        int a=0,b=0;boolean started=false;
        for(String line:patch.lines().toList()) {
            var match=range.matcher(line);
            if (match.matches()) {
                if(started) out.append("             ···\n");
                a=Integer.parseInt(match.group(1)); b=Integer.parseInt(match.group(2));started=true;
            } else if (started && !line.isEmpty() && " +-".indexOf(line.charAt(0))>=0) {
                char sign=line.charAt(0);
                String left=sign=='+'?"":""+a++, right=sign=='-'?"":""+b++;
                out.append(" ".repeat(Math.max(0,5-left.length()))).append(left).append(' ')
                   .append(" ".repeat(Math.max(0,5-right.length()))).append(right).append(' ').append(line).append('\n');
            } else if(line.startsWith("…")) out.append(line);
        }
        return started?out.toString():patch;
    }
}
