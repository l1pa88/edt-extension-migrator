package ru.cicd.edt.extensionmigrator;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.xtext.nodemodel.ICompositeNode;
import org.eclipse.xtext.nodemodel.util.NodeModelUtils;
import org.eclipse.xtext.parser.IParseResult;
import org.eclipse.xtext.parser.IParser;

import com._1c.g5.v8.dt.bsl.BslStandaloneSetup;
import com._1c.g5.v8.dt.bsl.model.Method;
import com._1c.g5.v8.dt.bsl.model.Module;
import com._1c.g5.v8.dt.bsl.model.Pragma;
import com._1c.g5.v8.dt.bsl.model.FormalParam;
import com.google.inject.Injector;

/** Parses both BSL revisions and reports method-level changes without applying source text. */
final class BslMethodAnalyzer {
    private static final Pattern EXTENSION_ANNOTATION = Pattern.compile(
            "(?iu)&\\s*(Перед|После|Вместо|ИзменениеИКонтроль|Before|After|Around|ChangeAndValidate)"
                    + "(?:\\s*\\(\\s*([^)]*)\\))?");
    private static volatile IParser parser;

    private BslMethodAnalyzer() { }

    static Result compare(String baseText, String sourceText) throws Exception {
        ParsedModule base = parse(baseText);
        ParsedModule source = parse(sourceText);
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
                            "", describe(after)));
                } else if (after == null) {
                    changes.add(new MethodChange(before.name, "Удалён", before.startLine, -1,
                            describe(before), ""));
                } else if (!before.text.equals(after.text)) {
                    changes.add(new MethodChange(after.name, "Изменён", before.startLine, after.startLine,
                            describe(before), describe(after)));
                }
            }
        }
        return new Result(List.copyOf(changes), base.moduleDirectives, source.moduleDirectives,
                base.syntaxErrors, source.syntaxErrors);
    }

    private static Map<String, List<MethodInfo>> byName(List<MethodInfo> methods) {
        Map<String, List<MethodInfo>> result = new LinkedHashMap<>();
        for (MethodInfo method : methods) {
            result.computeIfAbsent(method.name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(method);
        }
        return result;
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
            text.append("В одном из текстов BSL парсер EDT обнаружил синтаксические ошибки; результат неполный. ");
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
            }
        }
        return text.toString();
    }

    private static ParsedModule parse(String text) throws Exception {
        IParseResult result = parser().parse(new StringReader(text == null ? "" : text));
        if (!(result.getRootASTElement() instanceof Module module))
            throw new IllegalStateException("Парсер BSL не вернул модуль.");
        List<MethodInfo> methods = new ArrayList<>();
        for (Method method : module.getMethods()) {
            ICompositeNode node = NodeModelUtils.getNode(method);
            if (node == null) continue;
            List<String> directives = pragmaNames(method.getPragmas());
            List<String> annotations = extensionAnnotations(directives);
            List<String> parameters = new ArrayList<>();
            for (FormalParam parameter : method.getFormalParams()) {
                parameters.add((parameter.isByValue() ? "Знач " : "Ссыл " ) + parameter.getName()
                        + (parameter.getDefaultValue() == null ? "" : " = …"));
            }
            String signature = (method.isAsync() ? "Асинх " : "")
                    + (method instanceof com._1c.g5.v8.dt.bsl.model.Function ? "Функция " : "Процедура ")
                    + method.getName() + "(" + String.join(", ", parameters) + ")"
                    + (method.isExport() ? " Экспорт" : "");
            methods.add(new MethodInfo(method.getName(), signature, normalizeLines(node.getText()), node.getStartLine(),
                    method.isExport(), method.isAsync(), directives, annotations));
        }
        return new ParsedModule(List.copyOf(methods), pragmaNames(module.getDefaultPragmas()), result.hasSyntaxErrors());
    }

    private static String normalizeLines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static List<String> pragmaNames(List<Pragma> pragmas) {
        List<String> result = new ArrayList<>();
        for (Pragma pragma : pragmas) {
            String value = pragma.getValue();
            result.add("&" + pragma.getSymbol() + (value == null || value.isBlank() ? "" : "(" + value + ")"));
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

    private static IParser parser() {
        IParser existing = parser;
        if (existing != null) return existing;
        synchronized (BslMethodAnalyzer.class) {
            if (parser == null) {
                Injector injector = new BslStandaloneSetup().createInjectorAndDoEMFRegistration();
                parser = injector.getInstance(IParser.class);
            }
            return parser;
        }
    }

    record MethodChange(String name, String change, int oldLine, int newLine,
            String baseDescription, String sourceDescription) { }

    record Result(List<MethodChange> methods, List<String> baseDirectives, List<String> sourceDirectives,
            boolean baseHasSyntaxErrors, boolean sourceHasSyntaxErrors) { }

    private record MethodInfo(String name, String signature, String text, int startLine,
            boolean exported, boolean async, List<String> directives, List<String> annotations) { }

    private record ParsedModule(List<MethodInfo> methods, List<String> moduleDirectives, boolean syntaxErrors) { }
}
