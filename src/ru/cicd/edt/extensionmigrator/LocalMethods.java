package ru.cicd.edt.extensionmigrator;

import java.util.*;
import java.util.regex.*;

/** Rename only unqualified local calls. Preserve comments, literals and deleted base lines. */
final class LocalMethods {
    private LocalMethods() {}

    static boolean eligible(BslMethodAnalyzer.MethodChange method) {
        return "Добавлен".equals(method.change()) && !method.sourceExported() && !method.sourceAsync()
                && method.sourceDeclarationCount() == 1
                && Pattern.compile("(?imu)^\\h*(?:Процедура|Функция)\\h+" + Pattern.quote(method.name())
                        + "\\h*\\(").matcher(method.sourceText()).find();
    }

    static String rewrite(String code, List<BslMethodAnalyzer.MethodChange> methods, String prefix) {
        Map<String,String> names = new HashMap<>();
        for (var method : methods) {
            if (!eligible(method)) continue;
            String name = method.name();
            names.put(name.toLowerCase(Locale.ROOT), name.regionMatches(true, 0, prefix, 0, prefix.length())
                    ? name : prefix + name);
        }
        if (names.isEmpty()) return code;
        Pattern tokens = Pattern.compile("//[^\\n]*|\"(?:\"\"|[^\"])*\"|[\\p{L}_][\\p{L}\\p{N}_]*"
                + "|#(?:Удаление|КонецУдаления)\\b|\\S", Pattern.UNICODE_CASE | Pattern.CASE_INSENSITIVE);
        Matcher matcher = tokens.matcher(code);
        StringBuilder result = new StringBuilder();
        boolean deleted = false;
        String previous = "";
        while (matcher.find()) {
            String token = matcher.group();
            if (token.startsWith("//")) continue;
            if (token.equalsIgnoreCase("#Удаление")) deleted = true;
            if (token.equalsIgnoreCase("#КонецУдаления")) deleted = false;
            String replacement = names.get(token.toLowerCase(Locale.ROOT));
            if (replacement != null && !deleted && !previous.equals(".")) {
                int next = matcher.end();
                while (next < code.length() && Character.isWhitespace(code.charAt(next))) next++;
                if (next < code.length() && code.charAt(next) == '(')
                    matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
            }
            previous = token;
        }
        return matcher.appendTail(result).toString();
    }
}
