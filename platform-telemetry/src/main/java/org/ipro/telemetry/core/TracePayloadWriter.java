package org.ipro.telemetry.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ipro.telemetry.api.ErrorDetails;

/** Bounded UTF-8 serialization; rejected partial output is discarded, never sliced into JSON. */
final class TracePayloadWriter {
    private TracePayloadWriter() { }

    static String write(ObjectMapper mapper, Map<String, Object> root, int limit, boolean shortened) throws IOException {
        if (shortened) mark(root);
        String encoded = encode(mapper, root, limit);
        if (encoded != null) return encoded;
        if (stripSummaryExamples(root)) {
            mark(root);
            encoded = encode(mapper, root, limit);
            if (encoded != null) return encoded;
        }
        if (root.get("errorDetails") instanceof ErrorDetails error) {
            ErrorDetails compact = error.withoutStack();
            if (compact != error) {
                root.put("errorDetails", compact);
                encoded = encode(mapper, root, limit);
                if (encoded != null) return encoded;
            }
            root.remove("errorDetails");
            root.put("errorDetailsOmitted", true);
            mark(root);
            encoded = encode(mapper, root, limit);
            if (encoded != null) return encoded;
        } else {
            mark(root);
        }
        int removedSql = stripDetails(root);
        adjustSqlCapture(root, removedSql);
        encoded = encode(mapper, root, limit);
        if (encoded != null) return encoded;
        int removedFrames = countNodes(root) - 1;
        root.put("children", List.of());
        root.put("droppedFrames", ((Number) root.getOrDefault("droppedFrames", 0)).intValue() + removedFrames);
        root.remove("errorMessage"); root.remove("entityData"); root.remove("context");
        root.put("user", null);
        root.remove("sessionId");
        root.put("name", SqlCaptureBudget.truncate((String) root.get("name"), 128));
        root.put("traceId", SqlCaptureBudget.truncate((String) root.get("traceId"), 128));
        encoded = encode(mapper, root, limit);
        if (encoded == null) throw new IOException("Essential trace metadata exceeds payload budget");
        return encoded;
    }

    @SuppressWarnings("unchecked")
    private static boolean stripSummaryExamples(Map<String, Object> root) {
        var summary = (Map<String, Object>) root.get("sqlSummary");
        if (summary == null) return false;
        var slow = (List<?>) summary.put("slowSql", List.of());
        var repeated = (Map<String, Object>) summary.get("repeatedSql");
        if (slow.isEmpty() && repeated == null) return false;
        if (repeated != null) {
            repeated.remove("example");
            repeated.remove("exampleOrdinal");
        }
        summary.put("examplesOmitted", true);
        return true;
    }

    @SuppressWarnings("unchecked")
    private static void mark(Map<String, Object> root) {
        root.put("payloadTruncated", true); root.put("complete", false);
        List<String> limitations = new ArrayList<>((List<String>) root.getOrDefault("limitations", List.of()));
        if (!limitations.contains("PAYLOAD_LIMIT")) limitations.add("PAYLOAD_LIMIT");
        root.put("limitations", limitations);
        var capture = (Map<String, Object>) root.get("sqlCapture");
        if (capture != null) capture.put("payloadTruncated", true);
    }

    @SuppressWarnings("unchecked")
    private static int stripDetails(Map<String, Object> node) {
        int removed = ((List<?>) node.getOrDefault("sql", List.of())).size();
        node.remove("sql"); node.remove("entityData"); node.remove("context");
        for (var child : (List<Map<String, Object>>) node.getOrDefault("children", List.of())) removed += stripDetails(child);
        return removed;
    }

    @SuppressWarnings("unchecked")
    private static int countNodes(Map<String, Object> node) {
        int count = 1;
        for (var child : (List<Map<String, Object>>) node.getOrDefault("children", List.of())) count += countNodes(child);
        return count;
    }

    @SuppressWarnings("unchecked")
    private static void adjustSqlCapture(Map<String, Object> root, int removed) {
        var capture = (Map<String, Object>) root.get("sqlCapture");
        if (capture == null) return;
        capture.put("capturedExecutions", 0); capture.put("capturedIntervals", 0);
        capture.put("capturedTexts", 0); capture.put("truncatedTexts", 0);
        capture.put("droppedExecutions", ((Number) capture.getOrDefault("droppedExecutions", 0)).intValue() + removed);
    }

    private static String encode(ObjectMapper mapper, Map<String, Object> root, int limit) throws IOException {
        LimitedOutput out = new LimitedOutput(limit);
        try { mapper.writeValue(out, root); }
        catch (IOException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause())
                if (cause instanceof LimitReached) return null;
            throw failure;
        }
        return out.bytes.toString(StandardCharsets.UTF_8);
    }

    private static final class LimitedOutput extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int limit;
        LimitedOutput(int limit) { this.limit = limit; }
        @Override public void write(int value) throws IOException {
            if (bytes.size() >= limit) throw new LimitReached(); bytes.write(value);
        }
        @Override public void write(byte[] values, int offset, int length) throws IOException {
            if ((long) bytes.size() + length > limit) throw new LimitReached(); bytes.write(values, offset, length);
        }
    }
    private static final class LimitReached extends IOException { }
}
