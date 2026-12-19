package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.util.*;
import java.util.regex.*;

/** Coordinates are lines of the controlled base, never offsets in the expanded handler. */
final class ControlledMerge {
    record Plan(String preview, String original) {
        String apply(String module, String edited) throws IOException {
            if (original.isEmpty()) return module;
            int at = module.indexOf(original);
            if (at < 0 || at != module.lastIndexOf(original)) throw new IOException("Изменился исходный перехват.");
            return module.substring(0, at) + edited.stripTrailing() + module.substring(at + original.length());
        }
    }

    private record Patch(int start, int end, List<String> lines) {}
    private record Body(List<String> base, List<Patch> patches) {}
    private static final Pattern END = Pattern.compile("(?imu)^\\h*Конец(?:Процедуры|Функции)\\b[^\\r\\n]*");
    private static final Pattern HANDLER = Pattern.compile("(?imu)^\\h*&(ИзменениеИКонтроль|Вместо|После|Перед|Before|After|Around|ChangeAndValidate)\\h*\\(\\h*\"([^\"]+)\"\\h*\\)\\h*(?://[^\\r\\n]*)?$");

    static Plan prepare(String module, String draft, List<BslMethodAnalyzer.MethodChange> methods) throws IOException {
        Matcher found = HANDLER.matcher(module);
        int start = -1;
        while (found.find()) {
            String name = found.group(2);
            if (methods.stream().noneMatch(m -> m.name().equalsIgnoreCase(name))) continue;
            if (start >= 0 || methods.size() != 1 || !found.group(1).equalsIgnoreCase("ИзменениеИКонтроль"))
                throw new IOException("Уже есть перехват " + name + ". Для этого сочетания требуется ручное объединение.");
            start = found.start();
        }
        if (start < 0) return new Plan(draft, "");
        Matcher end = END.matcher(module);
        Matcher annotation = HANDLER.matcher(draft);
        Matcher last = END.matcher(draft);
        if (!end.find(start) || !annotation.find() || !annotation.group(1).equalsIgnoreCase("ИзменениеИКонтроль")
                || !last.find(annotation.end())) throw new IOException("Не удалось сопоставить контролируемые методы.");
        if (!context(module,start).equals(context(draft,annotation.start())))
            throw new IOException("Условия компиляции или директивы существующего перехвата отличаются.");
        String original = module.substring(start, end.end());
        String incoming = draft.substring(annotation.start(), last.end());
        Body old = parse(original), next = parse(incoming);
        if (!old.base.equals(next.base) || old.base.size() < 4)
            throw new IOException("Контролируемый код или сигнатура отличаются от релиза. Сначала обновите перехват.");
        List<Patch> all = new ArrayList<>(old.patches);
        for (Patch p : next.patches) {
            for (Patch q : old.patches) {
                if (p.start == q.start || p.start < q.end && q.start < p.end)
                    throw new IOException("Пересечение доработок в " + methods.get(0).name()
                            + ", строка метода " + Math.max(p.start, q.start) + ". Требуется ручное объединение.");
            }
            all.add(p);
        }
        all.sort(Comparator.comparingInt(Patch::start));
        List<String> merged = new ArrayList<>();
        int cursor = 0;
        for (Patch p : all) {
            merged.addAll(old.base.subList(cursor, p.start));
            merged.addAll(p.lines);
            cursor = p.end;
        }
        merged.addAll(old.base.subList(cursor, old.base.size()));
        String preview = String.join("\n", merged);
        if (!parse(preview).base.equals(old.base)) throw new IOException("Нарушена основа перехвата.");
        return new Plan(preview, original);
    }

    private static List<String> context(String code, int start) throws IOException {
        String prefix = code.substring(0,start);
        List<String> lines = prefix.lines().toList();
        List<String> context = new ArrayList<>(AnalyzeBranchChangesHandler.compilationContext(code,lines.size()+1));
        for (int i=lines.size()-1;i>=0;i--) {
            String line=lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("//")) continue;
            if (!line.startsWith("&")) break;
            context.add(line.toLowerCase(Locale.ROOT));
        }
        return context;
    }

    static void protect(String expected, String edited, String marker) throws IOException {
        String[] parts = expected.replace("\r\n","\n").split("(?m)^\\h*//\\h*" + Pattern.quote(marker) + "\\h*$",-1);
        String[] actual = edited.replace("\r\n","\n").split("(?m)^\\h*//\\h*" + Pattern.quote(marker) + "\\h*$",-1);
        if (parts.length < 3 || parts.length != actual.length || parts.length % 2 == 0)
            throw new IOException("Восстановите парные маркеры задачи.");
        for (int i=0; i<parts.length; i+=2)
            if (!parts[i].equals(actual[i])) throw new IOException("Изменять можно только код внутри маркеров текущей задачи.");
    }

    private static Body parse(String code) throws IOException {
        List<String> rows = code.lines().toList(), base = new ArrayList<>();
        List<Patch> patches = new ArrayList<>();
        for (int i=0; i<rows.size();) {
            String line = rows.get(i).strip().toLowerCase(Locale.ROOT);
            if (!line.startsWith("#")) { base.add(rows.get(i++)); continue; }
            int from = i, at = base.size();
            if (line.equals("#удаление")) {
                i = block(rows, i, "#КонецУдаления");
                base.addAll(rows.subList(from+1, i-1));
            }
            if (i<rows.size() && rows.get(i).strip().equalsIgnoreCase("#Вставка"))
                i = block(rows, i, "#КонецВставки");
            if (i == from) throw new IOException("Сложная структура препроцессора. Требуется ручное объединение.");
            patches.add(new Patch(at, base.size(), rows.subList(from,i)));
        }
        return new Body(base, patches);
    }

    private static int block(List<String> rows, int start, String end) throws IOException {
        for (int i=start+1; i<rows.size(); i++) {
            String token=rows.get(i).strip();
            if (token.equalsIgnoreCase(end)) return i+1;
            if (token.startsWith("#")) break;
        }
        throw new IOException("Ожидалась директива " + end);
    }
}
