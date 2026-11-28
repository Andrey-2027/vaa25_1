package org.ipro.telemetry.core;

import org.ipro.telemetry.api.SqlTemplateKey;
import org.ipro.telemetry.api.TraceLimits;

/** Shared by every frame of one operation; bounded before retaining SQL strings. */
final class SqlCaptureBudget {
    final TraceLimits limits;
    private int retained;
    private long retainedBytes;
    private long sequence;

    SqlCaptureBudget(TraceLimits limits) { this.limits = limits; }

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

    static long jsonBytes(String text) {
        if (text == null) return 4;
        long bytes = 2;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 32) bytes += 6;
            else if (c == '"' || c == '\\') bytes += 2;
            else if (c < 128) bytes++;
            else if (c < 2048) bytes += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) { bytes += 4; i++; }
            else bytes += 3;
        }
        return bytes;
    }
}
