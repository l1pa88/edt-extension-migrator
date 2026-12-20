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
        String oldKind = "";
        Matcher incomingAnnotation=HANDLER.matcher(draft);
        if (!incomingAnnotation.find()) return new Plan(draft,"");
        String kind=incomingAnnotation.group(1);
        while (found.find()) {
            String name = found.group(2);
            if (methods.stream().noneMatch(m -> m.name().equalsIgnoreCase(name))) continue;
            oldKind=found.group(1);
            if ((kind.equalsIgnoreCase("Перед") && oldKind.equalsIgnoreCase("После"))
                    || (kind.equalsIgnoreCase("После") && oldKind.equalsIgnoreCase("Перед"))) continue;
            if (start >= 0 || methods.size() != 1 || !oldKind.equalsIgnoreCase(kind)
                    || !Set.of("перед","после","изменениеиконтроль").contains(kind.toLowerCase(Locale.ROOT)))
                throw new IOException("Уже есть перехват " + name + ". Для этого сочетания требуется ручное объединение.");
            start = found.start();
        }
        if (start < 0) return new Plan(draft, "");
        Matcher end = END.matcher(module);
        Matcher annotation = HANDLER.matcher(draft);
        Matcher last = END.matcher(draft);
        if (!end.find(start) || !annotation.find()
                || !last.find(annotation.end())) throw new IOException("Не удалось сопоставить контролируемые методы.");
        if (!context(module,start).equals(context(draft,annotation.start())))
            throw new IOException("Условия компиляции или директивы существующего перехвата отличаются.");
        String original = module.substring(start, end.end());
        String incoming = draft.substring(annotation.start(), last.end());
        if (!kind.equalsIgnoreCase("ИзменениеИКонтроль")) {
            List<String> current=original.lines().toList(), added=incoming.lines().toList();
            if (current.size()<3 || added.size()<4 || !current.subList(0,2).equals(added.subList(0,2))
                    || Pattern.compile("(?iu)\\b(Возврат|Перейти|Return|Goto)\\b").matcher(original).find())
                throw new IOException("Сигнатура или управление существующего обработчика требует ручной проверки.");
            List<String> rows=new ArrayList<>(current);
            rows.addAll(rows.size()-1,added.subList(2,added.size()-1));
            return new Plan(String.join("\n",rows),original);
        }
        Body old = parse(original), next = parse(incoming);
        if (!old.base.equals(next.base) || old.base.size() < 4)
            throw new IOException("Контролируемый код или сигнатура отличаются от релиза. Сначала обновите перехват.");
        List<Patch> all = new ArrayList<>(old.patches);
        for (Patch p : next.patches) {
            boolean joined=false;
            for (Patch q : old.patches) {
                if(p.start==q.start && p.start==p.end && q.start==q.end) {
                    if(joined)throw new IOException("Несколько вставок в одной точке. Сверьте порядок вручную.");
                    all.set(all.indexOf(q),joinInsertions(q,p));
                    joined=true;
                    continue;
                }
                if (p.start == q.start || p.start < q.end && q.start < p.end)
                    throw new IOException("Пересечение доработок в " + methods.get(0).name()
                            + ", строка метода " + Math.max(p.start, q.start) + ". Требуется ручное объединение.");
            }
            if(!joined)all.add(p);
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

    private record Handler(int from,int to,String text) {}
    private static Handler controlled(String module,String name) throws IOException {
        var matcher=HANDLER.matcher(module);
        Handler result=null;
        while(matcher.find()) {
            if(!name.equalsIgnoreCase(matcher.group(2)))continue;
            var end=END.matcher(module);
            if(result!=null || !matcher.group(1).equalsIgnoreCase("ИзменениеИКонтроль") || !end.find(matcher.end()))
                throw new IOException("Для частичного обновления нужен один перехват &ИзменениеИКонтроль метода "+name);
            result=new Handler(matcher.start(),end.end(),module.substring(matcher.start(),end.end()));
        }
        if(result==null)throw new IOException("В истории нет контролируемого перехвата "+name+". Выберите все методы.");
        return result;
    }

    private static final Pattern TASK=Pattern.compile("(?i)^\\h*//\\h*(AFLT-\\d+)\\h*$");
    private static Set<String> owners(Patch patch) throws IOException {
        var result=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        String active=null;
        for(String row:patch.lines.subList(1,patch.lines.size()-1)) {
            var match=TASK.matcher(row);
            if(match.matches()) {
                if(active==null && result.add(match.group(1)))active=match.group(1);
                else if(match.group(1).equalsIgnoreCase(active))active=null;
                else throw new IOException("Нельзя объединить пересекающиеся маркеры.");
            } else if(!row.isBlank() && (active==null || row.stripLeading().matches("(?iu)^(Возврат|Перейти|Прервать|Продолжить|ВызватьИсключение|Return|Goto|Break|Continue|Raise)\\b.*")))
                throw new IOException("Проверьте порядок выполнения вставок вручную.");
        }
        if(active!=null || result.isEmpty())throw new IOException("Для объединения нужны парные маркеры задач.");
        return result;
    }

    private static Patch joinInsertions(Patch old,Patch added) throws IOException {
        var existing=owners(old);
        for(String owner:owners(added))
            if(existing.contains(owner))throw new IOException("Повторная вставка "+owner+" в той же строке.");
        var lines=new ArrayList<>(old.lines.subList(0,old.lines.size()-1));
        lines.addAll(added.lines.subList(1,added.lines.size()));
        return new Patch(old.start,old.end,List.copyOf(lines));
    }

    static void protectColleagues(String old,String next,String marker) throws IOException {
        if(!foreignBlocks(old,marker).equals(foreignBlocks(next,marker)))
            throw new IOException("Изменился блок другой задачи. Выполните ручную сверку.");
    }

    private static List<String> foreignBlocks(String code,String marker) throws IOException {
        var result=new ArrayList<String>();
        String owner=null;
        for(String row:code.lines().toList()) {
            var match=TASK.matcher(row);
            if(match.matches()) {
                String id=match.group(1);
                if(owner!=null && !owner.equalsIgnoreCase(id))
                    throw new IOException("Пересекаются маркеры "+owner+" и "+id+".");
                if(!id.equalsIgnoreCase(marker))result.add(row);
                owner=owner==null?id:null;
            } else if(owner!=null && !owner.equalsIgnoreCase(marker))result.add(row);
        }
        if(owner!=null)throw new IOException("Не закрыт маркер "+owner+".");
        return result;
    }

    static boolean sharedInsertion(String code,String marker) {
        boolean inside=false;
        Set<String> tags=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for(String line:code.lines().toList()) {
            if(line.strip().equalsIgnoreCase("#Вставка")) {inside=true;tags.clear();}
            if(line.strip().equalsIgnoreCase("#КонецВставки"))inside=false;
            if(!inside)continue;
            var match=TASK.matcher(line);
            if(match.matches())tags.add(match.group(1));
            if(tags.contains(marker) && tags.size()>1)return true;
        }
        return false;
    }

    static void verifyRelease(String module,List<TaskUpdate.Part> parts) throws IOException {
        for(var part:parts) {
            var annotation=HANDLER.matcher(part.code());
            if(!annotation.find() || !annotation.group(1).equalsIgnoreCase("ИзменениеИКонтроль"))continue;
            String name=part.method().name();
            var existing=HANDLER.matcher(module);
            while(existing.find()) {
                if(!existing.group(2).equalsIgnoreCase(name))continue;
                var old=controlled(module,name);
                var next=controlled(part.code(),name);
                var a=parse(old.text).base;
                var b=parse(next.text).base;
                if(!context(module,old.from).equals(context(part.code(),next.from)))
                    throw new IOException("Изменились директивы метода "+name+". Сверьте условия компиляции с релизом.");
                if(!a.equals(b)) {
                    int line=0;
                    while(line<Math.min(a.size(),b.size()) && a.get(line).equals(b.get(line)))line++;
                    throw new IOException("Основа перехвата "+name+" отличается от релиза в строке "+(line+1)
                            +" от начала перехвата. Сначала актуализируйте контролируемый код в EDT.");
                }
            }
        }
    }

    private record Region(int start,int end,String content,String base) {}

    // Match only the body inside a paired task marker. Coordinates refer to the unmodified release.
    private static Map<Integer,Region> regions(Body body,String marker) throws IOException {
        var regions=new LinkedHashMap<Integer,Region>();
        for(var patch:body.patches) {
            var rows=patch.lines;
            boolean inside=false;
            String owner=null;
            int open=-1;
            for(int i=0;i<rows.size();i++) {
                String token=rows.get(i).strip();
                if(token.equalsIgnoreCase("#Вставка"))inside=true;
                if(token.equalsIgnoreCase("#КонецВставки"))inside=false;
                var match=TASK.matcher(token);
                if(!match.matches())continue;
                if(!inside)throw new IOException("Маркер задачи находится вне вставки.");
                if(owner==null) {owner=match.group(1);open=i;continue;}
                if(!owner.equalsIgnoreCase(match.group(1)))throw new IOException("Маркеры разных задач пересекаются.");
                if(owner.equalsIgnoreCase(marker)) {
                    String content=String.join("\n",rows.subList(open+1,i))+"\n";
                    String base=String.join("\n",body.base.subList(patch.start,patch.end));
                    if(i==open+1 || regions.put(patch.start,new Region(patch.start,patch.end,content,base))!=null)
                        throw new IOException("Неоднозначная вставка "+marker+". Сверьте блоки вручную.");
                }
                owner=null;
            }
            if(owner!=null)throw new IOException("Нет парного маркера "+owner+".");
        }
        return regions;
    }

    private record Replacement(int from,int to,Region current,Region next) {}

    static LocalGit.Conflicts reviewWithoutHistory(String module,List<TaskUpdate.Part> parts,String marker) throws IOException {
        BslChecks.structure(module,marker);
        var changes=new ArrayList<Replacement>();
        for(var part:parts) {
            String name=part.method().name();
            Handler old=controlled(module,name), incoming=controlled(part.code(),name);
            Body existing=parse(old.text), proposed=parse(incoming.text);
            if(!context(module,old.from).equals(context(part.code(),incoming.from)) || !existing.base.equals(proposed.base))
                throw new IOException("Перехват "+name+" устарел. Сверьте сигнатуру, директивы и контролируемый код с релизом.");
            var left=regions(existing,marker);
            var right=regions(proposed,marker);
            if(left.isEmpty() || !left.keySet().equals(right.keySet()) || proposed.patches.size()!=right.size())
                throw new IOException("Для "+name+" изменился состав вставок. Без истории нельзя сопоставить все участки.");
            var tags=Pattern.compile("(?im)^\\h*//\\h*"+Pattern.quote(marker)+"\\h*$").matcher(old.text);
            for(var current:left.values()) {
                var next=right.get(current.start);
                if(current.end!=next.end || !tags.find())throw new IOException("Изменились границы вставки "+name);
                int start=tags.end()+1;
                if(!tags.find() || start>tags.start() || !old.text.substring(start,tags.start()).equals(current.content))
                    throw new IOException("Не удалось проверить границы маркеров "+name);
                if(!current.content.equals(next.content))
                    changes.add(new Replacement(old.from+start,old.from+tags.start(),current,next));
            }
            if(tags.find())throw new IOException("Обнаружены дополнительные маркеры "+marker);
        }
        if(changes.isEmpty())throw new IOException("Все выбранные вставки "+marker+" уже есть в расширении.");
        changes.sort(Comparator.comparingInt(Replacement::from));
        var fixed=new ArrayList<String>();
        var overlaps=new ArrayList<LocalGit.Overlap>();
        int cursor=0;
        for(var change:changes) {
            if(change.from<cursor)throw new IOException("Пересекающиеся блоки задачи.");
            fixed.add(module.substring(cursor,change.from));
            int line=(int)module.substring(0,change.from).lines().count()+1;
            overlaps.add(new LocalGit.Overlap(line,change.next.start+1,change.current.content,change.next.content,change.current.base));
            cursor=change.to;
        }
        fixed.add(module.substring(cursor));
        return new LocalGit.Conflicts(List.copyOf(fixed),List.copyOf(overlaps));
    }

    static String replaceSelected(String previous,String generated,String name,Pattern tag) throws IOException {
        Handler old=controlled(previous,name), next=controlled(generated,name);
        if(!tag.matcher(old.text).find() || !tag.matcher(next.text).find()
                || !context(previous,old.from).equals(context(generated,next.from))
                || !parse(old.text).base.equals(parse(next.text).base))
            throw new IOException("Изменились условия или основа перехвата "+name+". Выполните полную сверку.");
        return previous.substring(0,old.from)+next.text+previous.substring(old.to);
    }

    static String outsideSelected(String module,List<String> names) throws IOException {
        var handlers=new ArrayList<Handler>();
        for(String name:names)handlers.add(controlled(module,name));
        handlers.sort(Comparator.comparingInt(Handler::from).reversed());
        var result=new StringBuilder(module);
        for(var h:handlers)result.replace(h.from,h.to,"");
        return result.toString();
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
