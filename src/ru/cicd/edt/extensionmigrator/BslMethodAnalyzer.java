package ru.cicd.edt.extensionmigrator;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/** Parses both BSL revisions and reports method-level changes without applying source text. */
final class BslMethodAnalyzer {
    private static final Pattern EXTENSION_ANNOTATION = Pattern.compile(
            "(?iu)&\\s*(Перед|После|Вместо|ИзменениеИКонтроль|Before|After|Around|ChangeAndValidate)"
                    + "(?:\\s*\\(\\s*([^)]*)\\))?");
    private static volatile Object parser;

    private BslMethodAnalyzer() { }

    static Result compare(String baseText, String sourceText) throws Exception {
        ParsedModule base = parse(baseText);
        ParsedModule source = parse(sourceText);
        List<String> diagnostics = new ArrayList<>();
        if (base.syntaxErrors && !base.syntaxErrorDetails.isBlank())
            diagnostics.add("Базовая версия: " + base.syntaxErrorDetails);
        if (source.syntaxErrors && !source.syntaxErrorDetails.isBlank())
            diagnostics.add("Версия источника: " + source.syntaxErrorDetails);
        // The standalone EDT parser can report errors for otherwise valid project modules
        // (for example, because of project-specific preprocessor context). In that case its
        // AST diff is incomplete and can contain false positives. Use method-boundary parsing
        // for the diff instead of merging unreliable AST entries into it.
        if (base.syntaxErrors || source.syntaxErrors) {
            return new Result(List.copyOf(compareLexically(baseText, sourceText)),
                    base.moduleDirectives, source.moduleDirectives, base.syntaxErrors,
                    source.syntaxErrors, String.join("; ", diagnostics));
        }
        Map<String, List<MethodInfo>> oldMethods = byName(base.methods);
        Map<String, List<MethodInfo>> newMethods = byName(source.methods);
        Set<String> names = new LinkedHashSet<>(oldMethods.keySet());
        names.addAll(newMethods.keySet());
        List<MethodChange> changes = new ArrayList<>();
        for (String name : names) {
            List<MethodInfo> beforeMethods = oldMethods.getOrDefault(name, List.of());
            List<MethodInfo> afterMethods = newMethods.getOrDefault(name, List.of());
            int count = Math.max(beforeMethods.size(), afterMethods.size());
            for (int i = 0; i < count; i++) {
                MethodInfo before = i < beforeMethods.size() ? beforeMethods.get(i) : null;
                MethodInfo after = i < afterMethods.size() ? afterMethods.get(i) : null;
                if (before == null) {
                    changes.add(new MethodChange(after.name, "Добавлен", -1, after.startLine,
                            "", describe(after), false, after.function, false, after.exported, after.async,
                            afterMethods.size(), after.parameterModes,
                            executionDirectives(after.directives), "", after.text, List.of(), after.bodyStatements,
                            after.parameterDeclarations,
                            "Новый метод: его можно добавить в модуль расширения как собственный, без перехвата типового метода."));
                } else if (after == null) {
                    changes.add(new MethodChange(before.name, "Удалён", before.startLine, -1,
                            describe(before), "", before.function, false, false, false, false,
                            0, List.of(), List.of(), before.text, "", before.bodyStatements, List.of(),
                            List.of(),
                            "Метод удалён в источнике: автоматический перенос не предлагается; проверьте вызовы и зависимости."));
                } else if (!sameMethod(before, after)) {
                    changes.add(new MethodChange(after.name, "Изменён", before.startLine, after.startLine,
                            describe(before), describe(after), before.function, after.function, true,
                            after.exported, after.async,
                            afterMethods.size(), after.parameterModes,
                            executionDirectives(after.directives), before.text, after.text, before.bodyStatements,
                            after.bodyStatements, after.parameterDeclarations, recommend(before, after)));
                }
            }
        }
        // Some EDT parser versions return method EObject nodes whose Xtext node text
        // omits nested statement updates. Use full method slices for changed methods
        // so generated extension drafts have the exact target and source text.
        if (!normalizeLines(baseText == null ? "" : baseText)
                .equals(normalizeLines(sourceText == null ? "" : sourceText))) {
            for (MethodChange lexical : compareLexically(baseText, sourceText)) {
                int existing = -1;
                for (int i = 0; i < changes.size(); i++) {
                    MethodChange current = changes.get(i);
                    if (current.name.equalsIgnoreCase(lexical.name)
                            && current.change.equals(lexical.change)) { existing = i; break; }
                }
                if (existing < 0) changes.add(lexical);
                else {
                    MethodChange ast = changes.get(existing);
                    changes.set(existing, new MethodChange(ast.name, ast.change, lexical.oldLine, lexical.newLine,
                            ast.baseDescription, ast.sourceDescription, ast.baseFunction, ast.sourceFunction,
                            ast.hasBaseMethod, ast.sourceExported, ast.sourceAsync, ast.sourceDeclarationCount,
                            ast.sourceParameterModes, ast.sourceExecutionDirectives, lexical.baseText, lexical.sourceText,
                            ast.baseBodyStatements, ast.sourceBodyStatements, ast.sourceParameterDeclarations,
                            ast.recommendation));
                }
            }
        }
        return new Result(List.copyOf(changes), base.moduleDirectives, source.moduleDirectives,
                base.syntaxErrors, source.syntaxErrors, String.join("; ", diagnostics));
    }

    /** Replaces parser node text with the exact source slice, preserving its line breaks. */
    static List<MethodChange> restoreSourceFormatting(String sourceModule, List<MethodChange> changes) {
        List<MethodInfo> sourceMethods = lexicalMethods(sourceModule);
        List<MethodChange> formatted = new ArrayList<>(changes.size());
        for (MethodChange change : changes) {
            if ("Удалён".equals(change.change())) {
                formatted.add(change);
                continue;
            }
            List<MethodInfo> sameName = sourceMethods.stream()
                    .filter(method -> method.name.equalsIgnoreCase(change.name()))
                    .toList();
            // AST line numbers can drift when EDT recovered a module with syntax
            // errors. Keep the exact line match when available; otherwise use the
            // uniquely named source method (or the closest overload) so drafts do
            // not fall back to Xtext's whitespace-normalized node text.
            MethodInfo match = sameName.stream()
                    .filter(method -> method.startLine == change.newLine())
                    .findFirst()
                    .orElseGet(() -> sameName.stream()
                            .min(java.util.Comparator.comparingInt(method ->
                                    Math.abs(method.startLine - change.newLine())))
                            .orElse(null));
            if (match == null || match.text.isBlank()) {
                formatted.add(change);
                continue;
            }
            formatted.add(new MethodChange(change.name(), change.change(), change.oldLine(),
                    change.newLine(), change.baseDescription(), change.sourceDescription(),
                    change.baseFunction(), change.sourceFunction(), change.hasBaseMethod(), change.sourceExported(),
                    change.sourceAsync(), change.sourceDeclarationCount(), change.sourceParameterModes(),
                    change.sourceExecutionDirectives(), change.baseText(), match.text, change.baseBodyStatements(),
                    change.sourceBodyStatements(), change.sourceParameterDeclarations(), change.recommendation()));
        }
        return List.copyOf(formatted);
    }

    private static Map<String, List<MethodInfo>> byName(List<MethodInfo> methods) {
        Map<String, List<MethodInfo>> result = new LinkedHashMap<>();
        for (MethodInfo method : methods) {
            result.computeIfAbsent(method.name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(method);
        }
        return result;
    }

    private static boolean sameMethod(MethodInfo left, MethodInfo right) {
        return left.text.equals(right.text) && left.signature.equals(right.signature)
                && left.directives.equals(right.directives) && left.annotations.equals(right.annotations)
                && left.bodyStatements.equals(right.bodyStatements)
                && left.parameterDeclarations.equals(right.parameterDeclarations);
    }

    static List<MethodChange> compareLexically(String baseText, String sourceText) {
        Map<String, List<MethodInfo>> oldMethods = byName(lexicalMethods(baseText));
        Map<String, List<MethodInfo>> newMethods = byName(lexicalMethods(sourceText));
        Set<String> names = new LinkedHashSet<>(oldMethods.keySet());
        names.addAll(newMethods.keySet());
        List<MethodChange> changes = new ArrayList<>();
        for (String name : names) {
            List<MethodInfo> before = oldMethods.getOrDefault(name, List.of());
            List<MethodInfo> after = newMethods.getOrDefault(name, List.of());
            for (int i = 0; i < Math.max(before.size(), after.size()); i++) {
                MethodInfo oldMethod = i < before.size() ? before.get(i) : null;
                MethodInfo newMethod = i < after.size() ? after.get(i) : null;
                if (oldMethod == null && newMethod != null) {
                    changes.add(new MethodChange(newMethod.name, "Добавлен", -1, newMethod.startLine,
                            "", describe(newMethod), false, newMethod.function, false, newMethod.exported,
                            newMethod.async, after.size(), newMethod.parameterModes,
                            executionDirectives(newMethod.directives), "", newMethod.text,
                            List.of(), newMethod.bodyStatements, newMethod.parameterDeclarations,
                            "Метод выделен по границам BSL после неполного AST-разбора; проверьте сигнатуру и тело перед переносом."));
                } else if (newMethod == null && oldMethod != null) {
                    changes.add(new MethodChange(oldMethod.name, "Удалён", oldMethod.startLine, -1,
                            describe(oldMethod), "", oldMethod.function, false, false, false, false,
                            0, List.of(), List.of(), oldMethod.text, "", oldMethod.bodyStatements, List.of(),
                            List.of(), "Удаление метода требует ручного решения."));
                } else if (oldMethod != null && newMethod != null && !sameMethod(oldMethod, newMethod)) {
                    changes.add(new MethodChange(newMethod.name, "Изменён", oldMethod.startLine,
                            newMethod.startLine, describe(oldMethod), describe(newMethod), oldMethod.function,
                            newMethod.function, true, newMethod.exported, newMethod.async, after.size(),
                            newMethod.parameterModes, executionDirectives(newMethod.directives),
                            oldMethod.text, newMethod.text, oldMethod.bodyStatements,
                            newMethod.bodyStatements, newMethod.parameterDeclarations,
                            recommend(oldMethod, newMethod)
                                    + " Резервное сопоставление по границам BSL; проверьте метод вручную."));
                }
            }
        }
        return changes;
    }

    private static List<MethodInfo> lexicalMethods(String text) {
        String normalized = normalizeLines(text == null ? "" : text.replaceFirst("^\ufeff", ""));
        String[] lines = normalized.split("\n", -1);
        Pattern header = Pattern.compile(
                "^\\s*(?:(Асинх)\\s+)?(Процедура|Функция)\\s+([\\p{L}_][\\p{L}\\p{N}_]*)\\s*\\((.*)\\)\\s*(Экспорт)?\\s*$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Pattern ending = Pattern.compile("^\\s*Конец(?:Процедуры|Функции)\\s*;?(?:\\s*//.*)?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        List<MethodInfo> result = new ArrayList<>();
        for (int start = 0; start < lines.length; start++) {
            Matcher methodHeader = header.matcher(lines[start]);
            if (!methodHeader.matches()) continue;
            int end = start + 1;
            while (end < lines.length && !ending.matcher(lines[end]).matches()) end++;
            if (end == lines.length) continue;
            String methodText = String.join("\n", java.util.Arrays.copyOfRange(lines, start, end + 1));
            String kind = methodHeader.group(2);
            String name = methodHeader.group(3);
            String params = methodHeader.group(4).strip();
            List<String> declarations = params.isEmpty() ? List.of()
                    : java.util.Arrays.stream(params.split(",")).map(String::strip).toList();
            List<String> modes = declarations.stream().map(BslMethodAnalyzer::lexicalParameterDescriptor).toList();
            List<String> directives = new ArrayList<>();
            for (int directiveLine = start - 1; directiveLine >= 0; directiveLine--) {
                Matcher pragma = Pattern.compile("^\\s*(&[\\p{L}\\p{N}_]+)(?:\\s*\\((.*)\\))?\\s*$")
                        .matcher(lines[directiveLine]);
                if (!pragma.matches()) break;
                directives.add(0, pragma.group(1).toLowerCase(Locale.ROOT)
                        + (pragma.group(2) == null || pragma.group(2).isBlank()
                                ? "" : "(" + pragma.group(2).strip() + ")"));
            }
            List<String> body = java.util.Arrays.stream(lines, start + 1, end)
                    .map(String::strip).filter(line -> !line.isEmpty()).toList();
            String signature = (methodHeader.group(1) == null ? "" : "Асинх ") + kind + " " + name
                    + "(" + params + ")" + (methodHeader.group(5) == null ? "" : " Экспорт");
            result.add(new MethodInfo(name, signature, methodText, start + 1,
                    methodHeader.group(5) != null, methodHeader.group(1) != null,
                    kind.equalsIgnoreCase("Функция"), List.copyOf(directives), extensionAnnotations(directives),
                    modes, body, declarations));
            start = end;
        }
        return result;
    }

    private static String lexicalParameterDescriptor(String declaration) {
        String text = declaration.strip();
        boolean byValue = text.matches("(?iu)^Знач\\s+.*");
        if (byValue) text = text.replaceFirst("(?iu)^Знач\\s+", "");
        int equals = text.indexOf('=');
        String name = (equals < 0 ? text : text.substring(0, equals)).strip().toLowerCase(Locale.ROOT);
        String defaultValue = equals < 0 ? "" : text.substring(equals + 1).strip();
        return name + ":" + byValue + ":" + defaultValue;
    }

    private static String describe(MethodInfo method) {
        List<String> properties = new ArrayList<>();
        properties.add(method.signature);
        if (!method.directives.isEmpty()) properties.add("директивы: " + String.join(", ", method.directives));
        if (!method.annotations.isEmpty()) properties.add("аннотации: " + String.join(", ", method.annotations));
        return String.join("; ", properties);
    }

    static String describe(Result result) {
        StringBuilder text = new StringBuilder();
        if (result.baseHasSyntaxErrors || result.sourceHasSyntaxErrors)
            text.append("В одном из текстов BSL парсер EDT обнаружил синтаксические ошибки; результат неполный. ")
                    .append(result.syntaxErrorDetails).append(' ');
        if (!result.baseDirectives.equals(result.sourceDirectives))
            text.append("Директивы модуля: было [").append(String.join(", ", result.baseDirectives))
                    .append("], стало [").append(String.join(", ", result.sourceDirectives)).append("]. ");
        if (result.methods.isEmpty())
            text.append("Парсер не обнаружил изменений методов; изменения могут затрагивать директивы модуля или внефункциональный текст.");
        else {
            text.append("Методы по AST BSL:");
            for (MethodChange change : result.methods) {
                text.append("\n• ").append(change.change).append(" ").append(change.name);
                if (change.oldLine > 0) text.append(" (базовая строка ").append(change.oldLine).append(')');
                if (change.newLine > 0) text.append(" (строка источника ").append(change.newLine).append(')');
                if (!change.baseDescription.isBlank()) text.append("\n  Было: ").append(change.baseDescription);
                if (!change.sourceDescription.isBlank()) text.append("\n  Стало: ").append(change.sourceDescription);
                text.append("\n  Рекомендация по расширению: ").append(change.recommendation);
                if (!"Удалён".equals(change.change) && change.sourceFunction) {
                    text.append("\n  Ограничение расширения: для функций недоступны &Перед и &После; "
                            + "рассматривайте &Вместо или &ИзменениеИКонтроль.");
                }
                if (change.hasBaseMethod && change.baseFunction != change.sourceFunction) {
                    text.append("\n  Тип метода изменился между функцией и процедурой; "
                            + "способ перехвата нужно перепроверить для новой сигнатуры.");
                }
            }
        }
        return text.toString();
    }

    private static synchronized ParsedModule parse(String text) throws Exception {
        Object parserInstance = parser();
        Object parseResult = parserInstance.getClass().getMethod("parse", java.io.Reader.class)
                .invoke(parserInstance, new StringReader(text == null ? "" : text.replaceFirst("^\ufeff", "")));
        Object root = parseResult.getClass().getMethod("getRootASTElement").invoke(parseResult);
        if (root == null)
            throw new IllegalStateException("Парсер BSL не вернул модуль.");
        ClassLoader modelLoader = root.getClass().getClassLoader();
        Class<?> moduleType = modelLoader.loadClass("com._1c.g5.v8.dt.bsl.model.Module");
        if (!moduleType.isInstance(root))
            throw new IllegalStateException("Парсер BSL вернул объект " + root.getClass().getName()
                    + " вместо модели Module.");
        Class<?> methodType = modelLoader.loadClass("com._1c.g5.v8.dt.bsl.model.Method");
        Class<?> functionType = modelLoader.loadClass("com._1c.g5.v8.dt.bsl.model.Function");
        List<MethodInfo> methods = new ArrayList<>();
        for (Object method : asList(moduleType.getMethod("getMethods").invoke(root))) {
            Object node = nodeFor(method);
            if (node == null) continue;
            List<String> directives = pragmaNames(asList(methodType.getMethod("getPragmas").invoke(method)));
            List<String> annotations = extensionAnnotations(directives);
            List<String> parameters = new ArrayList<>();
            List<String> parameterDeclarations = new ArrayList<>();
            List<String> parameterModes = new ArrayList<>();
            for (Object parameter : asList(methodType.getMethod("getFormalParams").invoke(method))) {
                Class<?> parameterType = parameter.getClass();
                Object defaultExpression = parameterType.getMethod("getDefaultValue").invoke(parameter);
                String parameterName = (String) parameterType.getMethod("getName").invoke(parameter);
                boolean byValue = (boolean) parameterType.getMethod("isByValue").invoke(parameter);
                parameterModes.add(parameterDescriptor(parameter));
                Object defaultNode = defaultExpression == null ? null : nodeFor(defaultExpression);
                String defaultValue = defaultNode == null ? ""
                        : " = " + nodeText(defaultNode).strip();
                parameterDeclarations.add((byValue ? "Знач " : "") + parameterName + defaultValue);
                parameters.add((byValue ? "Знач " : "Ссыл ") + parameterName
                        + (defaultExpression == null ? "" : " = …"));
            }
            boolean async = (boolean) methodType.getMethod("isAsync").invoke(method);
            boolean exported = (boolean) methodType.getMethod("isExport").invoke(method);
            boolean function = functionType.isInstance(method);
            String name = (String) methodType.getMethod("getName").invoke(method);
            String signature = (async ? "Асинх " : "") + (function ? "Функция " : "Процедура ")
                    + name + "(" + String.join(", ", parameters) + ")" + (exported ? " Экспорт" : "");
            List<StatementPart> parts = new ArrayList<>();
            for (Object statement : asList(methodType.getMethod("getDeclareStatements").invoke(method))) {
                Object statementNode = nodeFor(statement);
                if (statementNode != null) parts.add(new StatementPart(nodeOffset(statementNode), nodeText(statementNode)));
            }
            for (Object statement : asList(methodType.getMethod("getStatements").invoke(method))) {
                Object statementNode = nodeFor(statement);
                if (statementNode != null) parts.add(new StatementPart(nodeOffset(statementNode), nodeText(statementNode)));
            }
            parts.sort(Comparator.comparingInt(StatementPart::offset));
            methods.add(new MethodInfo(name, signature, normalizeLines(nodeText(node)), nodeStartLine(node),
                    exported, async, function,
                    directives, annotations, List.copyOf(parameterModes),
                    parts.stream().map(part -> normalizeLines(part.text()).strip()).toList(),
                    List.copyOf(parameterDeclarations)));
        }
        boolean syntaxErrors = (boolean) parseResult.getClass().getMethod("hasSyntaxErrors").invoke(parseResult);
        String syntaxErrorDetails = syntaxErrors ? syntaxErrorDetails(parseResult) : "";
        return new ParsedModule(List.copyOf(methods),
                pragmaNames(asList(moduleType.getMethod("getDefaultPragmas").invoke(root))),
                syntaxErrors, syntaxErrorDetails);
    }

    private static String syntaxErrorDetails(Object parseResult) {
        List<String> details=new ArrayList<>();
        for (var node:((org.eclipse.xtext.parser.IParseResult)parseResult).getSyntaxErrors()) {
            var message=node.getSyntaxErrorMessage();
            if (message!=null) details.add("строка "+node.getStartLine()+": "+message.getMessage());
            if (details.size()==5) break;
        }
        return details.isEmpty() ? "Синтаксическая ошибка BSL" : String.join("; ",details);
    }

    private static MethodInfo isolated(String text) throws Exception {
        ParsedModule result=parse(text);
        if (result.syntaxErrors || result.methods.size()!=1)
            throw new java.io.IOException("Не удалось проверить метод BSL. "+result.syntaxErrorDetails);
        return result.methods.get(0);
    }

    static void validateDraft(String module,String marker) throws Exception {
        BslChecks.structure(module,marker);
        Set<String> seen=new LinkedHashSet<>();
        for (boolean after:List.of(false,true)) {
            String projection=BslChecks.project(module,after);
            if (seen.add(projection)) {
                ParsedModule parsed=parse(projection);
                if (parsed.syntaxErrors)
                    throw new java.io.IOException("Проверка "+(after?"итогового":"контролируемого")
                            +" модуля BSL. "+parsed.syntaxErrorDetails);
                // Standalone Xtext may omit inactive #Если branches. Parse every method in isolation too.
                for (String body:BslChecks.methods(projection)) if (seen.add(body)) isolated(body);
            }
        }
    }

    static void verifyChanges(String base,String next,List<MethodChange> changes) throws Exception {
        if (!BslChecks.outside(base).equals(BslChecks.outside(next)))
            throw new java.io.IOException("Есть изменения вне методов. Требуется ручной перенос модуля.");
        Map<String,List<MethodInfo>> left=byName(lexicalMethods(base)), right=byName(lexicalMethods(next));
        for (var change:changes) {
            String name=change.name.toLowerCase(Locale.ROOT);
            if (left.getOrDefault(name,List.of()).size()>1 || right.getOrDefault(name,List.of()).size()>1)
                throw new java.io.IOException("Повторное объявление метода "+change.name);
            if (change.newLine<1) throw new java.io.IOException("Удалён метод "+change.name+". Проверьте его вызовы.");
            MethodInfo current=isolated(change.sourceText);
            if (!current.name.equalsIgnoreCase(change.name) || !current.parameterModes.equals(change.sourceParameterModes)
                    || current.exported!=change.sourceExported || current.async!=change.sourceAsync
                    || current.function!=change.sourceFunction)
                throw new java.io.IOException("Неоднозначная сигнатура "+change.name);
            if (change.hasBaseMethod) {
                MethodInfo original=isolated(change.baseText);
                if (!original.name.equalsIgnoreCase(current.name) || original.async!=current.async
                        || original.exported!=current.exported || original.function!=current.function
                        || !original.parameterModes.equals(current.parameterModes))
                    throw new java.io.IOException("Изменена сигнатура "+change.name);
            }
        }
    }

    /** EDT/Xtext APIs expose EMF collections and lazy Iterable implementations, not always java.util.List. */
    private static List<?> asList(Object value) {
        if (value == null) return List.of();
        if (value instanceof List<?> list) return list;
        List<Object> result = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            iterable.forEach(result::add);
            return result;
        }
        if (value instanceof Iterator<?> iterator) {
            iterator.forEachRemaining(result::add);
            return result;
        }
        if (value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < length; i++) result.add(java.lang.reflect.Array.get(value, i));
            return result;
        }
        throw new IllegalStateException("Ожидался список/Iterable от API EDT, получен "
                + value.getClass().getName());
    }

    private static Object nodeFor(Object astNode) throws ReflectiveOperationException {
        var emfBundle = org.eclipse.core.runtime.Platform.getBundle("org.eclipse.emf.ecore");
        var xtextBundle = org.eclipse.core.runtime.Platform.getBundle("org.eclipse.xtext");
        if (emfBundle == null || xtextBundle == null) return null;
        Class<?> eObjectType = emfBundle.loadClass("org.eclipse.emf.ecore.EObject");
        if (!eObjectType.isInstance(astNode)) return null;
        Class<?> nodeUtilsType = xtextBundle.loadClass("org.eclipse.xtext.nodemodel.util.NodeModelUtils");
        Object node = nodeUtilsType.getMethod("getNode", eObjectType).invoke(null, astNode);
        return node;
    }

    private static String nodeText(Object node) throws ReflectiveOperationException {
        return (String) node.getClass().getMethod("getText").invoke(node);
    }

    private static int nodeOffset(Object node) throws ReflectiveOperationException {
        return (int) node.getClass().getMethod("getOffset").invoke(node);
    }

    private static int nodeStartLine(Object node) throws ReflectiveOperationException {
        return (int) node.getClass().getMethod("getStartLine").invoke(node);
    }

    private static String normalizeLines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static List<String> pragmaNames(List<?> pragmas) throws ReflectiveOperationException {
        List<String> result = new ArrayList<>();
        for (Object pragma : pragmas) {
            String value = (String) pragma.getClass().getMethod("getValue").invoke(pragma);
            String symbol = (String) pragma.getClass().getMethod("getSymbol").invoke(pragma);
            result.add("&" + symbol + (value == null || value.isBlank() ? "" : "(" + value + ")"));
        }
        return List.copyOf(result);
    }

    private static List<String> extensionAnnotations(List<String> pragmas) {
        Set<String> result = new LinkedHashSet<>();
        for (String pragma : pragmas) {
            Matcher matcher = EXTENSION_ANNOTATION.matcher(pragma);
            if (matcher.find()) result.add(pragma);
        }
        return List.copyOf(result);
    }

    private static List<String> executionDirectives(List<String> pragmas) {
        return pragmas.stream().filter(value -> !EXTENSION_ANNOTATION.matcher(value).find())
                .map(value -> value.toLowerCase(Locale.ROOT)).toList();
    }

    private static String parameterDescriptor(Object parameter) throws ReflectiveOperationException {
        Class<?> type = parameter.getClass();
        String defaultValue = "";
        Object defaultExpression = type.getMethod("getDefaultValue").invoke(parameter);
        if (defaultExpression != null) {
            Object node = nodeFor(defaultExpression);
            defaultValue = node == null ? "<неразобрано>" : nodeText(node).strip();
        }
        return ((String) type.getMethod("getName").invoke(parameter)).toLowerCase(Locale.ROOT) + ":"
                + type.getMethod("isByValue").invoke(parameter) + ":" + defaultValue;
    }

    private static String recommend(MethodInfo before, MethodInfo after) {
        if (before.function != after.function || before.async || after.async
                || before.exported != after.exported || !before.parameterModes.equals(after.parameterModes)
                || !executionDirectives(before.directives).equals(executionDirectives(after.directives)))
            return "Изменилась сигнатура, директива исполнения или async-тип метода: сначала согласуйте метод расширения с целевой моделью, автоматический выбор перехвата отложен.";
        List<String> oldStatements = before.bodyStatements;
        List<String> newStatements = after.bodyStatements;
        if (oldStatements.equals(newStatements))
            return "Тело метода по AST не изменилось: переносить код тела не нужно; проверьте изменение сигнатуры или директив.";
        if (before.bodyStatements.stream().anyMatch(x -> x.stripLeading().startsWith("#"))
                || after.bodyStatements.stream().anyMatch(x -> x.stripLeading().startsWith("#")))
            return "Возможна зависимость от препроцессора: предпочтительна &ИзменениеИКонтроль.";
        if (oldStatements.isEmpty() || newStatements.isEmpty())
            return "Изменено всё тело: предпочтительна &ИзменениеИКонтроль.";
        int insertion = indexOfSubsequence(newStatements, oldStatements);
        if (insertion >= 0) {
            if (newStatements.lastIndexOf(oldStatements.get(0))!=insertion)
                return "Повторяющийся фрагмент: предпочтительна &ИзменениеИКонтроль.";
            int beforeCount = insertion;
            int afterCount = newStatements.size() - insertion - oldStatements.size();
            if (beforeCount == 0 && afterCount == 0)
                return "Тело не содержит отличий по AST.";
            // A separate handler cannot share local variables or reproduce early exits.
            String original = String.join("\n", oldStatements);
            String fragment = String.join("\n", newStatements.subList(0, insertion)) + "\n"
                    + String.join("\n", newStatements.subList(insertion + oldStatements.size(), newStatements.size()));
            Pattern control = Pattern.compile("(?iu)\\b(Возврат|Перейти|Прервать|Продолжить|Return|Goto|Break|Continue)\\b");
            Pattern names = Pattern.compile("(?iu)\\b[\\p{L}_][\\p{L}\\p{N}_]*\\b");
            Matcher tokens = names.matcher(fragment);
            Set<String> used = new LinkedHashSet<>();
            names.matcher(original).results().forEach(m -> used.add(m.group().toLowerCase(Locale.ROOT)));
            boolean shared = false;
            while (tokens.find()) {
                String token = tokens.group().toLowerCase(Locale.ROOT);
                if (used.contains(token) && before.parameterModes.stream().noneMatch(p -> p.startsWith(token + ":"))) {
                    shared = true;
                    break;
                }
            }
            if (after.function || shared || control.matcher(fragment).find()
                    || afterCount > 0 && control.matcher(original).find()
                    || before.parameterModes.stream().anyMatch(p -> p.contains(":true:"))
                    || fragment.contains("#") || fragment.contains("|") || fragment.contains("//") || beforeCount > 0 && afterCount > 0)
                return "Возможна зависимость от контекста метода: предпочтительна &ИзменениеИКонтроль.";
            if (!after.function && (beforeCount == 0 || afterCount == 0)) {
                String annotation = beforeCount > 0 ? "&Перед" : "&После";
                return "Добавлен только префикс/суффикс тела: рекомендована " + annotation
                        + "; типовой метод остаётся, в расширение переносится только добавленный фрагмент.";
            }
            if (!after.function)
                return "Добавлен код до и после типового тела: рассмотрите сочетание &Перед + &После; переносить полный метод не требуется.";
            return "Добавлен код на границе тела функции: &Перед/&После для функции недоступны; рассмотрите &ИзменениеИКонтроль, иначе &Вместо.";
        }
        int prefix = commonPrefix(oldStatements, newStatements);
        int suffix = commonSuffix(oldStatements, newStatements, prefix);
        int unchanged = Math.max(prefix + suffix, commonSubsequenceLength(oldStatements, newStatements));
        int smaller = Math.min(oldStatements.size(), newStatements.size());
        if (smaller >= 3 && unchanged >= 2 && unchanged * 2 >= smaller)
            return "Изменён ограниченный участок тела при сохранении соседних операторов: предпочтительна &ИзменениеИКонтроль, чтобы сохранить типовой код вокруг правки.";
        return "Существенно изменено тело метода: рассмотрите &Вместо с полным методом из источника; это заменяет типовой метод и переносит на расширение ответственность за всю его логику.";
    }

    private static int commonSubsequenceLength(List<String> left, List<String> right) {
        if ((long) left.size() * right.size() > 1_000_000L) return 0;
        int[] previous = new int[right.size() + 1];
        int[] current = new int[right.size() + 1];
        for (String leftLine : left) {
            for (int j = 1; j <= right.size(); j++)
                current[j] = leftLine.equals(right.get(j - 1))
                        ? previous[j - 1] + 1 : Math.max(previous[j], current[j - 1]);
            int[] swap = previous;
            previous = current;
            current = swap;
            java.util.Arrays.fill(current, 0);
        }
        return previous[right.size()];
    }

    private static int indexOfSubsequence(List<String> values, List<String> sequence) {
        if (sequence.isEmpty() || sequence.size() > values.size()) return -1;
        for (int i = 0; i <= values.size() - sequence.size(); i++) {
            if (values.subList(i, i + sequence.size()).equals(sequence)) return i;
        }
        return -1;
    }

    private static int commonPrefix(List<String> left, List<String> right) {
        int count = 0;
        while (count < left.size() && count < right.size() && left.get(count).equals(right.get(count))) count++;
        return count;
    }

    private static int commonSuffix(List<String> left, List<String> right, int prefix) {
        int count = 0;
        while (count < left.size() - prefix && count < right.size() - prefix
                && left.get(left.size() - 1 - count).equals(right.get(right.size() - 1 - count))) count++;
        return count;
    }

    private static Object parser() throws Exception {
        Object existing = parser;
        if (existing != null) return existing;
        synchronized (BslMethodAnalyzer.class) {
            if (parser == null) {
                var bslBundle = org.eclipse.core.runtime.Platform.getBundle("com._1c.g5.v8.dt.bsl");
                var xtextBundle = org.eclipse.core.runtime.Platform.getBundle("org.eclipse.xtext");
                if (bslBundle == null || xtextBundle == null)
                    throw new IllegalStateException("Пакет парсера BSL EDT недоступен.");
                Class<?> setupType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.BslStandaloneSetup");
                Object setup = setupType.getDeclaredConstructor().newInstance();
                Object injector = setupType.getMethod("createInjectorAndDoEMFRegistration").invoke(setup);
                Class<?> parserType = xtextBundle.loadClass("org.eclipse.xtext.parser.IParser");
                var guiceBundle = org.eclipse.core.runtime.Platform.getBundle("com.google.inject");
                if (guiceBundle == null) throw new IllegalStateException("Пакет Guice EDT недоступен.");
                Class<?> injectorType = guiceBundle.loadClass("com.google.inject.Injector");
                parser = injectorType.getMethod("getInstance", Class.class).invoke(injector, parserType);
            }
            return parser;
        }
    }

    record MethodChange(String name, String change, int oldLine, int newLine,
            String baseDescription, String sourceDescription, boolean baseFunction,
            boolean sourceFunction, boolean hasBaseMethod, boolean sourceExported, boolean sourceAsync,
            int sourceDeclarationCount, List<String> sourceParameterModes,
            List<String> sourceExecutionDirectives, String baseText, String sourceText,
            List<String> baseBodyStatements,
            List<String> sourceBodyStatements, List<String> sourceParameterDeclarations,
            String recommendation) { }

    record Result(List<MethodChange> methods, List<String> baseDirectives, List<String> sourceDirectives,
            boolean baseHasSyntaxErrors, boolean sourceHasSyntaxErrors, String syntaxErrorDetails) { }

    private record MethodInfo(String name, String signature, String text, int startLine,
            boolean exported, boolean async, boolean function, List<String> directives, List<String> annotations,
            List<String> parameterModes, List<String> bodyStatements, List<String> parameterDeclarations) { }

    private record StatementPart(int offset, String text) { }

    private record ParsedModule(List<MethodInfo> methods, List<String> moduleDirectives, boolean syntaxErrors,
            String syntaxErrorDetails) { }
}
