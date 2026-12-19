package ru.cicd.edt.extensionmigrator;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Static references to common modules newly introduced by this change. */
final class Dependencies {
    private static final String ID = "[\\p{L}_][\\p{L}\\p{N}_]*";
    private static final Pattern SKIP = Pattern.compile("//[^\\r\\n]*|\"(?:\"\"|[^\"])*+\"");
    private static final Pattern CALL = Pattern.compile("(?<![.\\p{L}\\p{N}_])("+ID+")\\s*\\.\\s*("+ID+")\\s*\\(");
    private static final Pattern EXPORT = Pattern.compile("(?imu)^\\h*(?:(?:Асинх|Async)\\h+)?(?:Процедура|Функция|Procedure|Function)\\s+("+ID+")\\s*\\([^)]*\\)\\s*(?:Экспорт|Export)\\b");
    private final Map<String,Path> modules = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String,Set<String>> exports = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    Dependencies(Path project, List<String> changes) throws IOException {
        Path dir = project.resolve("src/CommonModules");
        if (Files.isDirectory(dir)) try (var entries = Files.list(dir)) {
            entries.forEach(p -> modules.put(p.getFileName().toString(),p.resolve("Module.bsl")));
        }
        for (String change : changes) {
            var name = Pattern.compile("(?:^|/)src/CommonModules/("+ID+")/").matcher(change);
            if (name.find()) modules.putIfAbsent(name.group(1),dir.resolve(name.group(1)).resolve("Module.bsl"));
        }
    }

    private Set<String> calls(String text) {
        Set<String> result = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Matcher m = CALL.matcher(SKIP.matcher(text).replaceAll(" "));
        while (m.find()) if (modules.containsKey(m.group(1))) result.add(m.group(1)+"."+m.group(2));
        return result;
    }

    String check(List<BslMethodAnalyzer.MethodChange> changes) {
        Set<String> missing = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var change : changes) {
            if (change.newLine()<1) continue;
            var added = calls(change.sourceText());
            if (change.oldLine()>0) added.removeAll(calls(change.baseText()));
            for (String call : added) {
                String module = call.substring(0,call.indexOf('.'));
                Set<String> names = exports.computeIfAbsent(module, name -> {
                    Set<String> found = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                    try {
                        Matcher m = EXPORT.matcher(SKIP.matcher(Files.readString(modules.get(name))).replaceAll(" "));
                        while (m.find()) found.add(m.group(1));
                    } catch (IOException ignored) { /* Report as unverified. */ }
                    return found;
                });
                if (!names.contains(call.substring(module.length()+1))) missing.add(call);
            }
        }
        return missing.isEmpty() ? "" : "Проверьте зависимости. В основной конфигурации не подтверждён экспорт методов: "
                + String.join(", ",missing);
    }
}
