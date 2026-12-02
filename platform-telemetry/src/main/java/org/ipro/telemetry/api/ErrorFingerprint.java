package org.ipro.telemetry.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/** Versioned cause identity. Limited fingerprints group only witnesses of the same occurrence. */
public record ErrorFingerprint(int version, String value, boolean limited) {
    private static final int VERSION = 2;
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern STRUCTURAL_NAME = Pattern.compile(
            "(?iu)(\\b(?:constraint|index|table|ограничение|индекс|таблица))\\s+"
                    + "(\"(?:[^\"]|\"\")+\"|'(?:[^']|'')+'|[\\p{L}\\p{N}_.-]+)");
    private static final Pattern UUID_TOKEN = Pattern.compile(
            "(?i)\\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\b");
    private static final String ID_NAME = "(?:[\\p{L}\\p{N}_]+Id|(?iu:id|[\\p{L}\\p{N}_]+_id|идентификатор))";
    private static final Pattern NAMED_ID = Pattern.compile(
            "(\\b" + ID_NAME + "\\b\\s*[:=]\\s*)(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[\\p{L}\\p{N}_-]+)");
    private static final Pattern NUMBERED_ID = Pattern.compile(
            "(\\b" + ID_NAME + "\\b\\s+|\\b(?:[\\p{L}_$][\\p{L}\\p{N}_$]*\\.)+"
                    + "[\\p{L}_$][\\p{L}\\p{N}_$]*#)[+-]?\\d+\\b");
    private static final Pattern JDBC_KEY_VALUE = Pattern.compile(
            "(?im)(^[\\t ]*(?:Detail:[\\t ]*)?Key[\\t ]*\\([^\\r\\n]*?\\)[\\t ]*=[\\t ]*)"
                    + "\\([^\\r\\n]*\\)(?=[\\t ]*(?:already exists|is not present|is still referenced|$))");
    private static final Pattern H2_INDEX_VALUES = Pattern.compile(
            "(?i)(\\bON[\\t ]+[^\\r\\n]+?[\\t ]+VALUES[\\t ]*)\\([^\\r\\n]*\\)(?=\"[\\t ]*;)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    public ErrorFingerprint {
        if (version != VERSION || value == null || !HEX.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid error fingerprint");
        }
    }

    /** Computes a fingerprint from the same detached error data used by historical recomputation. */
    public static ErrorFingerprint from(ErrorDetails details, String occurrenceId) {
        var root = details == null || details.causes().isEmpty() ? null : details.causes().getLast();
        var location = details == null ? null : details.location();
        if (root == null || !present(details.rootCauseType()) || !Objects.equals(root.type(), details.rootCauseType())
                || details.causeCycle() || location == null || !present(location.className()) || !present(location.methodName())
                || relevantTextMayBeTruncated(details, root)) {
            return present(occurrenceId) ? new ErrorFingerprint(VERSION, hash("limited", occurrenceId), true) : null;
        }
        return new ErrorFingerprint(VERSION, hash("structured", root.type(), location.className(), location.methodName(),
                details.codeSource(), details.diagnosticCode(), normalize(root.message())), false);
    }

    /** Keeps all witnesses of one occurrence on the same versioned cause key within the request. */
    public static ErrorFingerprint forOccurrence(ErrorDetails details, ErrorOccurrences.Reference occurrence) {
        return occurrence == null ? null : ErrorOccurrences.fingerprint(details, occurrence.occurrenceId());
    }

    private static boolean relevantTextMayBeTruncated(ErrorDetails details, ErrorDetails.Cause root) {
        return details.textTruncated() && (atLimit(root.message(), ErrorDetails.MAX_CAUSE_MESSAGE)
                || atLimit(root.type(), ErrorDetails.MAX_TYPE_LENGTH)
                || atLimit(details.location().className(), ErrorDetails.MAX_TYPE_LENGTH)
                || atLimit(details.location().methodName(), ErrorDetails.MAX_TYPE_LENGTH)
                || atLimit(details.diagnosticCode(), ErrorDetails.MAX_CODE_LENGTH));
    }

    private static boolean atLimit(String value, int limit) {
        return value != null && value.length() >= limit - 1;
    }

    private static boolean present(String text) {
        return text != null && !text.isBlank();
    }

    private static String normalize(String message) {
        if (message == null) return null;
        String normalized = JDBC_KEY_VALUE.matcher(message).replaceAll("$1(?)");
        normalized = H2_INDEX_VALUES.matcher(normalized).replaceAll("$1(?)");
        var identifiers = STRUCTURAL_NAME.matcher(normalized);
        StringBuilder result = new StringBuilder(normalized.length());
        int previous = 0;
        while (identifiers.find()) {
            result.append(normalizeValues(normalized.substring(previous, identifiers.start())));
            result.append(identifiers.group(1)).append(' ').append(identifiers.group(2));
            previous = identifiers.end();
        }
        return result.append(normalizeValues(normalized.substring(previous))).toString().strip();
    }

    private static String normalizeValues(String text) {
        String normalized = NAMED_ID.matcher(text).replaceAll("$1<id>");
        normalized = NUMBERED_ID.matcher(normalized).replaceAll("$1<id>");
        normalized = UUID_TOKEN.matcher(normalized).replaceAll("<uuid>");
        return WHITESPACE.matcher(normalized).replaceAll(" ");
    }

    private static String hash(String... parts) {
        StringBuilder canonical = new StringBuilder("error-fingerprint-v2:");
        for (String part : parts) {
            if (part == null) canonical.append("-:");
            else canonical.append(part.length()).append(':').append(part);
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
