package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import java.util.regex.*;

/** Validate both projections of each controlled handler independently. */
final class BslChecks {
    private static final Pattern HEAD = Pattern.compile("(?iu)^\\h*(?:Асинх\\h+)?(Процедура|Функция)\\h+([\\p{L}_][\\p{L}\\p{N}_]*)\\h*\\(");
    private static final Pattern END = Pattern.compile("(?iu)^\\h*Конец(Процедуры|Функции)\\b");
    private static final Pattern CONTROL = Pattern.compile("(?iu)^#(Удаление|Вставка|КонецУдаления|КонецВставки)\\b");
    private static final Pattern HOOK = Pattern.compile("(?iu)^&(Перед|После|Вместо|ИзменениеИКонтроль|Before|After|Around|ChangeAndValidate)\\h*\\(\\h*\"([^\"]+)\"\\h*\\)");
    private static final Pattern TASK = Pattern.compile("(?iu)^//\\h*(AFLT-\\d+)\\h*$");

    static String project(String code, boolean after) throws IOException {
        StringBuilder text=new StringBuilder();
        int block=0, line=0;
        for (String row:code.lines().toList()) {
            line++;
            String token=row.strip();
            Matcher match=CONTROL.matcher(token);
            if (match.find()) {
                String kind=match.group(1).toLowerCase(Locale.ROOT);
                boolean close=kind.startsWith("конец");
                int type=kind.contains("удален") ? 1 : 2;
                if (block!=(close ? type : 0)) throw new IOException("Нарушена пара директив, строка "+line);
                block=close ? 0 : type;
            } else if (block==0 || block==(after ? 2 : 1)) text.append(row);
            text.append('\n');
        }
        if (block!=0) throw new IOException("Не закрыта директива изменения.");
        return text.toString();
    }

    static List<String> methods(String text) throws IOException {
        List<String> result=new ArrayList<>();
        String kind=null;
        StringBuilder part=new StringBuilder();
        for (String row:text.lines().toList()) {
            Matcher head=HEAD.matcher(row), end=END.matcher(row);
            if (head.find()) {
                if (kind!=null) throw new IOException("Вложенное объявление "+head.group(2));
                kind=head.group(1);
            }
            if (kind!=null) part.append(row).append('\n');
            if (end.find()) {
                if (kind==null || kind.equalsIgnoreCase("Процедура")!=end.group(1).equalsIgnoreCase("Процедуры"))
                    throw new IOException("Неверное завершение метода: "+row);
                result.add(part.toString());
                part.setLength(0);
                kind=null;
            }
        }
        if (kind!=null) throw new IOException("Не найден конец метода.");
        return result;
    }

    static void structure(String text, String marker) throws IOException {
        Set<String> names=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Map<String,Set<String>> hooks=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int count=0;
        for (String row:text.lines().toList()) {
            String token=row.strip();
            Matcher task=TASK.matcher(token);
            if (task.matches()) {
                if (task.group(1).equalsIgnoreCase(marker)) count++;
                else if (count%2!=0) throw new IOException("Маркеры разных задач пересекаются.");
            }
            Matcher head=HEAD.matcher(row);
            if (head.find() && !names.add(head.group(2))) throw new IOException("Повторное объявление "+head.group(2));
            Matcher hook=HOOK.matcher(token);
            if (hook.find()) {
                var kinds=hooks.computeIfAbsent(hook.group(2),k->new HashSet<>());
                String type=switch(hook.group(1).toLowerCase(Locale.ROOT)) {
                    case "перед","before" -> "before";
                    case "после","after" -> "after";
                    default -> "replace";
                };
                if (!kinds.add(type) || kinds.size()>1 && kinds.contains("replace"))
                    throw new IOException("Несовместимые перехваты "+hook.group(2));
            }
            if (token.matches("^(<<<<<<<|=======|>>>>>>>).*")) throw new IOException("Остались маркеры конфликта.");
        }
        if (count<2 || count%2!=0) throw new IOException("Не найдена пара маркеров "+marker);
        for (boolean after:List.of(false,true))
            if (methods(project(text,after)).size()!=names.size() || names.isEmpty())
                throw new IOException("Нарушены границы обработчиков.");
    }

    static String outside(String module) throws IOException {
        StringBuilder result=new StringBuilder();
        boolean inside=false;
        for (String line:module.replaceFirst("^\ufeff","").lines().toList()) {
            if (HEAD.matcher(line).find()) inside=true;
            String value=line.strip();
            if (!inside && !value.isBlank() && !value.startsWith("//")
                    && !value.matches("(?iu)^&На[\\p{L}]+\\h*(?://.*)?$"))
                result.append(value).append('\n');
            if (END.matcher(line).find()) inside=false;
        }
        if (inside) throw new IOException("Неполная структура модуля.");
        return result.toString();
    }
}
