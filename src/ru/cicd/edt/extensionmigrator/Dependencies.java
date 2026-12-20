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

    static Map<String,List<String>> graph(Map<String,List<BslMethodAnalyzer.MethodChange>> files) {
        try {return graph(files,files);}
        catch(IOException impossible) { throw new IllegalStateException(impossible); }
    }

    static Map<String,List<String>> graph(Map<String,List<BslMethodAnalyzer.MethodChange>> files,
            Map<String,List<BslMethodAnalyzer.MethodChange>> selected) throws IOException {
        Map<String,String> changed=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Pattern common=Pattern.compile("(?:^|/)CommonModules/("+ID+")/Module\\.bsl$");
        files.forEach((path,methods)->{
            Matcher found=common.matcher(path);
            if(found.find()) for (var method:methods) changed.put(found.group(1)+"."+method.name(),path);
        });
        Map<String,List<String>> result=new LinkedHashMap<>();
        for(var entry:selected.entrySet()) {
            var path=entry.getKey();
            var methods=entry.getValue();
            Set<String> targets=new LinkedHashSet<>();
            for (var method:methods) {
                Matcher call=CALL.matcher(SKIP.matcher(method.sourceText()).replaceAll(" "));
                while(call.find()) {
                    String dependency=changed.get(call.group(1)+"."+call.group(2));
                    if (dependency!=null && !path.equals(dependency)) {
                        if(selected.containsKey(dependency) && selected.get(dependency).stream()
                                .noneMatch(m->m.name().equalsIgnoreCase(call.group(2))))
                            throw new IOException("Отметьте связанный метод "+call.group(1)+"."+call.group(2)+".");
                        targets.add(dependency);
                    }
                }
            }
            result.put(path,List.copyOf(targets));
        }
        return result;
    }

    static void linkFormHandlers(Map<String,List<String>> graph,String form,
            List<String> handlers,List<String> changedMethods) {
        if (handlers.stream().noneMatch(name->changedMethods.stream().anyMatch(name::equalsIgnoreCase))) return;
        String module=form.substring(0,form.lastIndexOf('/')+1)+"Module.bsl";
        var required=new LinkedHashSet<>(graph.getOrDefault(form,List.of()));
        required.add(module);
        graph.put(form,List.copyOf(required));
    }

    static void linkStructure(Map<String,List<String>> graph,String metadata,Set<String> names,
            Map<String,String> sources) {
        String directory=metadata.substring(0,metadata.lastIndexOf('/')+1);
        sources.forEach((path,text)->{
            if (!path.startsWith(directory) || !path.endsWith(".bsl")) return;
            Matcher identifiers=Pattern.compile(ID).matcher(SKIP.matcher(text).replaceAll(" "));
            while (identifiers.find()) {
                if (!names.contains(identifiers.group())) continue;
                var required=new LinkedHashSet<>(graph.getOrDefault(path,List.of()));
                required.add(metadata);
                graph.put(path,List.copyOf(required));
                break;
            }
        });
    }

    static List<String> order(Map<String,List<String>> graph,Set<String> selected,Set<String> done)
            throws IOException {
        List<String> result=new ArrayList<>();
        Set<String> left=new LinkedHashSet<>(selected);
        left.removeAll(done);
        while (!left.isEmpty()) {
            int prior=left.size();
            for (Iterator<String> it=left.iterator();it.hasNext();) {
                String path=it.next();
                List<String> required=graph.getOrDefault(path,List.of());
                for(String file:required) if (!done.contains(file) && !selected.contains(file))
                    throw new IOException("Отметьте также связанный файл "+file);
                if (required.stream().anyMatch(left::contains)) continue;
                result.add(path);
                it.remove();
            }
            if (prior==left.size()) throw new IOException("Циклические зависимости. Согласуйте перенос вручную: "+String.join(", ",left));
        }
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
