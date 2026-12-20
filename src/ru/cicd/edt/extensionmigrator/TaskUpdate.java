package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

/** The baseline stays in the user's Eclipse state area and is never part of the checkout. */
final class TaskUpdate {
    record Part(BslMethodAnalyzer.MethodChange method,String code) {}
    record State(String original,String generated) {}
    record Draft(String preview,String original,State state,Path history,State prior,LocalGit.Conflicts review) {
        Draft(String preview,String original,State state,Path history,State prior) {
            this(preview,original,state,history,prior,null);
        }
        void remember() throws IOException { save(history,state); }
        void undo() throws IOException {
            if (!state.equals(load(history))) throw new IOException("История переноса уже изменилась.");
            if (prior==null) Files.deleteIfExists(history);
            else save(history,prior);
        }
    }

    static Path location(Path state,String identity) throws Exception {
        byte[] key=MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
        return state.resolve("transfers").resolve(HexFormat.of().formatHex(key)+".gz");
    }

    static Draft prepare(Path history,String module,String marker,List<Part> parts) throws Exception {
        return prepare(history,module,marker,parts,null);
    }

    static String insertHandler(String module,String region,String code) throws IOException {
        var directives=Pattern.compile("(?imu)^\\h*#(Область|КонецОбласти|Region|EndRegion)\\b(?:\\h+([\\p{L}\\p{N}_]+))?").matcher(module);
        int depth=0, position=-1, before=-1;
        var order=List.of("обработчикисобытийэлементовшапкиформы","обработчикисобытийэлементовтаблицыформы",
                "обработчикикомандформы","служебныепроцедурыифункции","инициализация");
        int rank=order.indexOf(region.toLowerCase(Locale.ROOT));
        boolean matching=false;
        while (directives.find()) {
            String type=directives.group(1);
            if (type.equalsIgnoreCase("Область") || type.equalsIgnoreCase("Region")) {
                if (depth++==0) {
                    matching=region.equalsIgnoreCase(directives.group(2));
                    String existing=Objects.toString(directives.group(2),"").toLowerCase(Locale.ROOT);
                    if (before<0 && order.indexOf(existing)>rank) before=directives.start();
                }
            } else {
                if (--depth<0) throw new IOException("Лишний конец области в модуле формы.");
                if (depth==0 && matching) {
                    if (position>=0) throw new IOException("Повторная область "+region+" в модуле формы.");
                    position=directives.start();
                }
            }
        }
        if (depth!=0) throw new IOException("Незакрытая область в модуле формы.");
        String block=code.stripTrailing()+"\n\n";
        if (position>=0) return module.substring(0,position)+"\n"+block+module.substring(position);
        if (before>=0) return module.substring(0,before)+"#Область "+region+"\n\n"+block
                +"#КонецОбласти\n\n"+module.substring(before);
        return module+(module.isEmpty()?"":module.endsWith("\n")?"\n":"\n\n")
                +"#Область "+region+"\n\n"+block+"#КонецОбласти\n";
    }

    static Draft prepare(Path history,String module,String marker,List<Part> parts,PropertyTransfer.Plan form) throws Exception {
        return prepare(history,module,marker,parts,form,false);
    }

    static Draft prepare(Path history,String module,String marker,List<Part> parts,PropertyTransfer.Plan form,
            boolean resolveOverlap) throws Exception {
        return prepare(history,module,marker,parts,form,resolveOverlap,false);
    }

    static Draft prepare(Path history,String module,String marker,List<Part> parts,PropertyTransfer.Plan form,
            boolean resolveOverlap,boolean partial) throws Exception {
        String actual=lf(module);
        Pattern tag=Pattern.compile("(?im)^\\h*//\\h*"+Pattern.quote(marker)+"\\h*$");
        boolean repeat=tag.matcher(actual).find();
        ControlledMerge.verifyRelease(actual,parts);
        State previous=load(history);
        if (repeat && previous==null) {
            var review=ControlledMerge.reviewWithoutHistory(actual,parts,marker);
            String preview=review.resolve(review.blocks().stream().map(LocalGit.Overlap::task).toList());
            ControlledMerge.protect(actual,preview,marker);
            ControlledMerge.protectColleagues(actual,preview,marker);
            BslChecks.structure(preview,marker);
            return new Draft(preview,module,null,history,null,review);
        }
        String baseline=repeat ? previous.original : actual;
        String result=baseline;
        for (Part part:parts) {
            if (part.code.isBlank()) throw new IOException("Нет черновика для "+part.method.name());
            var patch=ControlledMerge.prepare(result,part.code,List.of(part.method));
            if (patch.original().isEmpty()) {
                if (form!=null && LocalMethods.eligible(part.method)) {
                    var binding=form.additions().stream().filter(a->a.handlers().stream()
                            .anyMatch(part.method.name()::equalsIgnoreCase)).findFirst();
                    if (binding.isPresent()) {
                        String region=binding.get().tag().equals("formCommands")
                                ? "ОбработчикиКомандФормы" : "ОбработчикиСобытийЭлементовШапкиФормы";
                        result=insertHandler(result,region,part.code);
                        continue;
                    }
                }
                result+=result.isEmpty() ? "" : result.endsWith("\n") ? "\n" : "\n\n";
                result+=part.code.stripTrailing()+"\n";
            } else result=patch.apply(result,patch.preview());
        }
        if (partial && repeat) {
            String selected=previous.generated;
            for(var part:parts)
                selected=ControlledMerge.replaceSelected(selected,result,part.method.name(),tag);
            result=selected;
        }
        State next=new State(baseline,result);
        if (repeat) {
            if (previous.generated.equals(result)) throw new IOException("Изменения задачи уже перенесены. Ручные правки сохранены.");
            result=LocalGit.merge(actual,previous.generated,result,null);
            if (result==null && resolveOverlap) {
                // A manual resolution can replace only this task's paired regions.
                ControlledMerge.protect(previous.generated,actual,marker);
                ControlledMerge.protect(previous.generated,next.generated,marker);
                result=next.generated;
            }
            if (result==null) throw new IOException("Новая версия задачи пересекается с ручными правками или другой задачей. Модуль сохранён без изменений.");
            if (tag.matcher(result).results().count()!=tag.matcher(next.generated).results().count())
                throw new IOException("Количество блоков задачи после слияния не совпадает. Сверьте изменения вручную.");
        }
        if (partial && repeat) {
            var names=parts.stream().map(p->p.method.name()).toList();
            if(!ControlledMerge.outsideSelected(actual,names).equals(ControlledMerge.outsideSelected(result,names)))
                throw new IOException("Изменился код вне выбранных перехватов. Требуется полная сверка.");
        }
        ControlledMerge.protectColleagues(actual,result,marker);
        BslChecks.structure(result,marker);
        if (result.equals(actual)) throw new IOException("Все изменения задачи уже внесены.");
        return new Draft(result,module,next,history,previous);
    }

    private static String lf(String value) { return value.replace("\r\n","\n").replace('\r','\n'); }

    private static void save(Path path,State state) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp=Files.createTempFile(path.getParent(),"update-",".tmp");
        try {
            try (var stream=new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp)))) {
                for (String value:List.of(state.original,state.generated)) {
                    byte[] data=value.getBytes(StandardCharsets.UTF_8);
                    stream.writeInt(data.length);
                    stream.write(data);
                }
            }
            Files.move(tmp,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(tmp); }
    }

    private static State load(Path path) throws IOException {
        if (!Files.exists(path)) return null;
        try (var stream=new DataInputStream(new GZIPInputStream(Files.newInputStream(path)))) {
            var state=new State(read(stream),read(stream));
            if (stream.read()!=-1) throw new IOException("Повреждена история переноса.");
            return state;
        }
    }

    private static String read(DataInputStream stream) throws IOException {
        int n=stream.readInt();
        if (n<0 || n>64*1024*1024) throw new IOException("Некорректный размер истории переноса.");
        byte[] bytes=stream.readNBytes(n);
        if (bytes.length!=n) throw new EOFException("Неполная история переноса.");
        return new String(bytes,StandardCharsets.UTF_8);
    }
}
