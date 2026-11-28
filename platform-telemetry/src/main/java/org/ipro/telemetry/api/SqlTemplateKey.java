package org.ipro.telemetry.api;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Stable fingerprint for the full JDBC SQL text in a supported statement. */
public final class SqlTemplateKey {
    private static final String PREFIX = "v1:";
    private static final String OPERATORS = "+-*/<>=~!@#%^&|`?:";

    private SqlTemplateKey() { }

    /** Returns a key from the original, unshortened SQL, or null when the text is unknown. */
    public static String from(String sql) {
        if (sql == null || sql.isBlank()) return null;
        MessageDigest digest = sha256();
        digest.update((byte) 1);
        if (!normalize(sql, digest)) {
            // For ambiguous syntax, keep exact text in a separate hash domain.
            digest.reset();
            digest.update((byte) 0);
            update(digest, sql, 0, sql.length());
        }
        return PREFIX + HexFormat.of().formatHex(digest.digest());
    }

    static boolean valid(String key) {
        if (key == null || key.length() != PREFIX.length() + 64 || !key.startsWith(PREFIX)) return false;
        for (int i = PREFIX.length(); i < key.length(); i++) {
            char c = key.charAt(i);
            if (!(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f')) return false;
        }
        return true;
    }

    private static boolean normalize(String sql, MessageDigest digest) {
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (space(c)) {
                int start = i;
                boolean newline = false;
                do {
                    newline |= c == '\n' || c == '\r';
                    i++;
                    if (i == sql.length()) break;
                    c = sql.charAt(i);
                } while (space(c));
                if (start > 0 && i < sql.length()) {
                    char left = sql.charAt(start - 1);
                    if (keepSpace(left, c)) {
                        // Some SQL dialects concatenate string literals across line breaks.
                        update(digest, left == '\'' && c == '\'' && newline ? '\n' : ' ');
                    }
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                int end = quotedEnd(sql, i, c);
                if (end < 0) return false;
                update(digest, sql, i, end);
                i = end;
                continue;
            }
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
            if (c == '$' || c == '`' || c == '[' || c == '\\'
                    || c == '-' && next == '-' || c == '/' && next == '*'
                    || c == '&' && (next == '"' || next == '\'')) return false;
            // Fold ordinary ASCII spelling, leaving quoted and non-ASCII text untouched.
            update(digest, c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
            i++;
        }
        return true;
    }

    private static boolean keepSpace(char left, char right) {
        if (OPERATORS.indexOf(left) >= 0 && OPERATORS.indexOf(right) >= 0) return true;
        return !separator(left) && !separator(right);
    }

    private static boolean separator(char c) {
        return c == '(' || c == ')' || c == ',' || c == ';' || c == '=' || c == '<' || c == '>';
    }

    private static boolean space(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\f';
    }

    private static int quotedEnd(String sql, int start, char quote) {
        for (int i = start + 1; i < sql.length(); i++) {
            if (quote == '\'' && sql.charAt(i) == '\\') return -1;
            if (sql.charAt(i) == quote) {
                if (i + 1 == sql.length() || sql.charAt(i + 1) != quote) return i + 1;
                i++;
            }
        }
        return -1;
    }

    private static void update(MessageDigest digest, String sql, int start, int end) {
        for (int i = start; i < end; i++) update(digest, sql.charAt(i));
    }

    private static void update(MessageDigest digest, char c) {
        // UTF-16BE code units keep the hashing working set independent of statement length.
        digest.update((byte) (c >>> 8));
        digest.update((byte) c);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
