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
    record Draft(String preview,String original,State state,Path history,State prior) {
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
        String actual=lf(module);
        Pattern tag=Pattern.compile("(?im)^\\h*//\\h*"+Pattern.quote(marker)+"\\h*$");
        boolean repeat=tag.matcher(actual).find();
        State previous=load(history);
        if (repeat && previous==null)
            throw new IOException("В модуле уже есть "+marker+". Нет истории первого переноса в этой рабочей области. Сверьте изменения вручную.");
        String baseline=repeat ? previous.original : actual;
        String result=baseline;
        for (Part part:parts) {
            if (part.code.isBlank()) throw new IOException("Нет черновика для "+part.method.name());
            var patch=ControlledMerge.prepare(result,part.code,List.of(part.method));
            if (patch.original().isEmpty()) {
                result+=result.isEmpty() ? "" : result.endsWith("\n") ? "\n" : "\n\n";
                result+=part.code.stripTrailing()+"\n";
            } else result=patch.apply(result,patch.preview());
        }
        State next=new State(baseline,result);
        if (repeat) {
            if (previous.generated.equals(result)) throw new IOException("Изменения задачи уже перенесены. Ручные правки сохранены.");
            result=LocalGit.merge(actual,previous.generated,result,null);
            if (result==null) throw new IOException("Новая версия задачи пересекается с ручными правками или другой задачей. Модуль сохранён без изменений.");
            if (tag.matcher(result).results().count()!=tag.matcher(next.generated).results().count())
                throw new IOException("Количество блоков задачи после слияния не совпадает. Сверьте изменения вручную.");
        }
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
