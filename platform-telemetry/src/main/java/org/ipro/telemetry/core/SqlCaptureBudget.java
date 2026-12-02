package org.ipro.telemetry.core;

import org.ipro.telemetry.api.SqlTemplateKey;
import org.ipro.telemetry.api.TraceLimits;

/** Shared by every frame of one operation; bounds retained SQL and measurement context. */
final class SqlCaptureBudget {
    final TraceLimits limits;
    private int retained;
    private long retainedBytes;
    private long sequence;

    SqlCaptureBudget(TraceLimits limits) { this.limits = limits; }

    boolean reserveContext(long bytes) {
        // Leave half the payload for frame structure, metadata and counters.
        if (bytes > limits.payloadBytes() / 2L - retainedBytes) return false;
        retainedBytes += bytes;
        return true;
    }

    SqlRecord retain(String sql, long duration, Long start, Long end, boolean batch, boolean alreadyTruncated,
                     String templateKey) {
        if (retained >= limits.sqlExecutions()) return null;
        String text = truncate(sql, limits.sqlTextLength());
        boolean truncated = alreadyTruncated || (sql != null && text.length() != sql.length());
        long bytes = 256L + jsonBytes(text);
        // Reserve room for service structure, source metadata and completeness counters.
        long availableBytes = (limits.payloadBytes() - 4096L) / 2 - retainedBytes;
        if (bytes > availableBytes) return null;
        // Hash the original text, even when the retained display prefix is shorter.
        if (templateKey == null && !alreadyTruncated) templateKey = SqlTemplateKey.from(sql);
        if (templateKey != null) bytes += 16L + jsonBytes(templateKey);
        if (bytes > availableBytes) return null;
        retained++; retainedBytes += bytes;
        return new SqlRecord(text, duration, start, end, start == null ? null : "sql-" + (++sequence), batch, truncated,
                templateKey);
    }

    static String truncate(String value, int length) {
        if (value == null || value.length() <= length) return value;
        int end = length;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1)) && Character.isLowSurrogate(value.charAt(end))) end--;
        return value.substring(0, end);
    }

    static String truncate(String value, int length, long jsonBudget) {
        if (value == null) return null;
        long remaining = jsonBudget - 2; // surrounding quotes
        int end = 0;
        int limit = Math.min(length, value.length());
        while (end < limit && (remaining -= jsonCharBytes(value.charAt(end))) >= 0) end++;
        return truncate(value, end);
    }

    static long jsonBytes(String text) {
        if (text == null) return 4;
        long bytes = 2;
        for (int i = 0; i < text.length(); i++) bytes += jsonCharBytes(text.charAt(i));
        return bytes;
    }

    private static int jsonCharBytes(char c) {
        // Jackson's UTF-8 generator escapes surrogate code units by default.
        if (c < 32 || Character.isSurrogate(c)) return 6;
        if (c == '"' || c == '\\') return 2;
        if (c < 128) return 1;
        return c < 2048 ? 2 : 3;
    }
}
