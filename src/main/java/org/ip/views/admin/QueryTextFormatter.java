package org.ip.views.admin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Presentation only: preserves every non-whitespace token, including protected regions verbatim. */
final class QueryTextFormatter {
    record Result(String text, boolean formatted, String limitation) { }
    private enum Kind { SPACE, WORD, PROTECTED, SYMBOL }
    private record Token(Kind kind, String text) {
        boolean word(String value) { return kind == Kind.WORD && text.equalsIgnoreCase(value); }
    }
    private static final Set<String> CLAUSES = Set.of("SELECT","FROM","WHERE","GROUP","HAVING","ORDER",
            "LIMIT","OFFSET","FETCH","UNION","EXCEPT","INTERSECT","RETURNING","VALUES","SET","JOIN",
            "LEFT","RIGHT","INNER","FULL","CROSS","INSERT","UPDATE","DELETE","WITH");
    private QueryTextFormatter() { }

    static Result format(String source) {
        if (source == null || source.isBlank()) return new Result(source == null ? "" : source, false, null);
        List<Token> tokens = tokenize(source);
        if (tokens == null) return new Result(source, false,
                "Безопасное форматирование этого фрагмента недоступно. Показан исходный SQL.");
        var out = new StringBuilder();
        var queryDepths = new HashSet<Integer>(); queryDepths.add(0);
        int depth = 0;
        boolean space = false, afterComma = false, afterClause = false;
        Token previous = null;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.kind() == Kind.SPACE) { space = true; continue; }
            if (t.text().equals(")")) {
                if (depth == 0) return unbalanced(source);
                if (queryDepths.remove(depth)) line(out, Math.max(0, depth - 1));
                depth--;
            }
            String upper = t.kind() == Kind.WORD ? t.text().toUpperCase(Locale.ROOT) : "";
            boolean clause = queryDepths.contains(depth) && CLAUSES.contains(upper);
            // JOIN modifiers belong on the JOIN line, not on several separate lines.
            boolean joinContinuation = previous != null && (previous.word("LEFT") || previous.word("RIGHT")
                    || previous.word("INNER") || previous.word("FULL") || previous.word("CROSS") || previous.word("OUTER"));
            boolean safeBoundary = space || previous == null || previous.text().equals("(") || afterComma;
            if (clause && safeBoundary && !joinContinuation) line(out, depth);
            else if (afterComma && queryDepths.contains(depth)) line(out, depth + 1);
            else if (space && afterClause && queryDepths.contains(depth)) line(out, depth + 1);
            else if (space && !out.isEmpty() && !endsInWhitespace(out)) out.append(' ');
            else if (!out.isEmpty() && out.charAt(out.length() - 1) == '\n') out.append("  ".repeat(depth));
            out.append(t.text());
            afterComma = t.text().equals(",");
            afterClause = t.word("SELECT") || t.word("WHERE") || t.word("HAVING") || t.word("SET") || t.word("VALUES");
            if (t.text().equals("(")) {
                depth++;
                Token following = next(tokens, i + 1);
                if (following != null && (following.word("SELECT") || following.word("WITH"))) queryDepths.add(depth);
            }
            previous = t; space = false;
        }
        if (depth != 0) return unbalanced(source);
        String formatted = out.toString();
        return new Result(formatted, !formatted.equals(source), null);
    }

    private static Result unbalanced(String source) {
        return new Result(source, false, "Незавершённый фрагмент SQL. Показан исходный текст.");
    }
    private static Token next(List<Token> tokens, int i) {
        for (; i < tokens.size(); i++) if (tokens.get(i).kind() != Kind.SPACE) return tokens.get(i);
        return null;
    }
    private static boolean endsInWhitespace(StringBuilder out) { return Character.isWhitespace(out.charAt(out.length() - 1)); }
    private static void line(StringBuilder out, int indent) {
        // Never trim an existing token: a line-comment terminator is part of the protected text.
        if (!out.isEmpty() && out.charAt(out.length() - 1) != '\n' && out.charAt(out.length() - 1) != '\r') out.append('\n');
        out.append("  ".repeat(indent));
    }

    private static List<Token> tokenize(String sql) {
        var result = new ArrayList<Token>();
        for (int i = 0; i < sql.length();) {
            int start = i; char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) i++;
                result.add(new Token(Kind.SPACE, sql.substring(start,i))); continue;
            }
            if (sql.startsWith("--", i)) {
                i += 2; while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
                if (i < sql.length() && sql.charAt(i) == '\r') i++;
                if (i < sql.length() && sql.charAt(i) == '\n') i++;
            } else if (sql.startsWith("/*", i)) {
                int nesting = 1; i += 2;
                while (i < sql.length() && nesting > 0) {
                    if (sql.startsWith("/*", i)) { nesting++; i += 2; }
                    else if (sql.startsWith("*/", i)) { nesting--; i += 2; }
                    else i++;
                }
                if (nesting != 0) return null;
            } else if (c == '\'' || c == '"' || c == '`' || c == '[') {
                char close = c == '[' ? ']' : c;
                boolean escapes = c == '\'' && i > 0 && (sql.charAt(i - 1) == 'e' || sql.charAt(i - 1) == 'E')
                        && (i < 2 || !Character.isJavaIdentifierPart(sql.charAt(i - 2)));
                boolean closed = false; i++;
                while (i < sql.length()) {
                    char current = sql.charAt(i++);
                    if (current == '\\' && c == '\'') {
                        // The dialect/session rules of an ordinary backslash string are unknown.
                        if (!escapes || i == sql.length()) return null;
                        i++;
                    } else if (current == close) {
                        if (i < sql.length() && sql.charAt(i) == close) i++;
                        else { closed = true; break; }
                    }
                }
                if (!closed) return null;
            } else if (c == '$' && dollarDelimiter(sql, i) != null) {
                String delimiter = dollarDelimiter(sql, i);
                int end = sql.indexOf(delimiter, i + delimiter.length());
                if (end < 0) return null;
                i = end + delimiter.length();
            } else if (Character.isLetterOrDigit(c) || c == '_') {
                i++;
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) i++;
                result.add(new Token(Kind.WORD, sql.substring(start,i))); continue;
            } else {
                i++;
                result.add(new Token(Kind.SYMBOL, sql.substring(start,i))); continue;
            }
            result.add(new Token(Kind.PROTECTED, sql.substring(start,i)));
        }
        return result;
    }
    private static String dollarDelimiter(String sql, int start) {
        int i = start + 1;
        if (i < sql.length() && sql.charAt(i) == '$') return "$$";
        if (i == sql.length() || !(Character.isLetter(sql.charAt(i)) || sql.charAt(i) == '_')) return null;
        for (i++; i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_'); i++) { }
        return i < sql.length() && sql.charAt(i) == '$' ? sql.substring(start, i + 1) : null;
    }
}
