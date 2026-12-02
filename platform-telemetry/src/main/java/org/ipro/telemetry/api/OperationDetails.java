package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Immutable operation snapshot shared by readers, UI and export. Nullable metrics
 * mean unknown, including self/subtree values in legacy flat payloads.
 */
public record OperationDetails(
        int schemaVersion,
        String operationId,
        String traceId,
        Instant startedAt,
        String user,
        String sessionId,
        String errorMessage,
        Origin origin,
        int droppedFrames,
        boolean complete,
        List<String> limitations,
        Node root,
        SqlCapture sqlCapture,
        SqlSummary sqlSummary,
        UUID sessionKey) {

    public static final int CURRENT_SCHEMA_VERSION = 2;

    public OperationDetails {
        limitations = List.copyOf(limitations);
    }

    public OperationDetails(int schemaVersion, String operationId, String traceId, Instant startedAt,
                            String user, String sessionId, String errorMessage, Origin origin,
                            int droppedFrames, boolean complete, List<String> limitations, Node root) {
        this(schemaVersion, operationId, traceId, startedAt, user, sessionId, errorMessage, origin,
                droppedFrames, complete, limitations, root, null);
    }

    public OperationDetails(int schemaVersion, String operationId, String traceId, Instant startedAt,
                            String user, String sessionId, String errorMessage, Origin origin,
                            int droppedFrames, boolean complete, List<String> limitations, Node root,
                            SqlCapture sqlCapture) {
        this(schemaVersion, operationId, traceId, startedAt, user, sessionId, errorMessage, origin,
                droppedFrames, complete, limitations, root, sqlCapture, null);
    }

    public OperationDetails(int schemaVersion, String operationId, String traceId, Instant startedAt,
                            String user, String sessionId, String errorMessage, Origin origin,
                            int droppedFrames, boolean complete, List<String> limitations, Node root,
                            SqlCapture sqlCapture, SqlSummary sqlSummary) {
        this(schemaVersion, operationId, traceId, startedAt, user, sessionId, errorMessage, origin,
                droppedFrames, complete, limitations, root, sqlCapture, sqlSummary, null);
    }

    /** One installation, one application start, and an optional known build. */
    public record Origin(String instanceId, String runId, String build) { }

    public record SqlStats(Integer count, Double totalMs, Double maxMs) { }

    // An absolute offset and an end computed as start + duration can round differently.
    static boolean exceedsTimeBoundary(double timeMs, double boundaryMs) {
        return timeMs > boundaryMs && timeMs - boundaryMs > Math.ulp(timeMs) * 4;
    }

    public record Statement(String text, Double durationMs, Double startMs, Double endMs,
                            String executionId, boolean batch, boolean textTruncated, List<String> limitations,
                            String templateKey) {
        public Statement {
            if (templateKey != null && (!SqlTemplateKey.valid(templateKey) || text == null
                    || (text.isBlank() && !textTruncated))) {
                templateKey = null;
                var codes = new java.util.LinkedHashSet<>(limitations);
                codes.add("INVALID_SQL_TEMPLATE_KEY");
                limitations = List.copyOf(codes);
            }
            limitations = List.copyOf(limitations);
        }
        public Statement(String text, Double durationMs, Double startMs, Double endMs, String executionId,
                         boolean batch, boolean textTruncated, List<String> limitations) {
            this(text, durationMs, startMs, endMs, executionId, batch, textTruncated, limitations, null);
        }
        public Statement(String text, Double durationMs) {
            this(text, durationMs, null, null, null, false, false, text == null || text.isBlank()
                    ? List.of("SQL_INTERVAL_NOT_RECORDED", "SQL_TEXT_NOT_RECORDED") : List.of("SQL_INTERVAL_NOT_RECORDED"));
        }
        public boolean hasInterval() {
            return startMs != null && endMs != null && Double.isFinite(startMs) && Double.isFinite(endMs)
                    && startMs >= 0 && endMs >= startMs && executionId != null && !executionId.isBlank()
                    && durationMs != null && Double.isFinite(durationMs) && durationMs >= 0
                    && Math.abs(endMs - startMs - durationMs) <= Math.max(0.000001, Math.ulp(Math.max(startMs, endMs)) * 4)
                    && limitations.stream().noneMatch(Statement::limitsInterval);
        }
        static boolean limitsInterval(String code) {
            return code.equals("INVALID_SQL_INTERVAL") || code.equals("SQL_OUTSIDE_OWNER")
                    || code.equals("SQL_OWNER_INTERVAL_UNKNOWN") || code.equals("DUPLICATE_SQL_EXECUTION")
                    || code.equals("SQL_INTERVAL_NOT_RECORDED");
        }
        public Statement forOwner(Double ownerStartMs, Double ownerDurationMs) {
            var codes = new java.util.LinkedHashSet<>(limitations);
            if (startMs == null && endMs == null) codes.add("SQL_INTERVAL_NOT_RECORDED");
            else if (startMs == null || endMs == null || !Double.isFinite(startMs) || !Double.isFinite(endMs)
                    || startMs < 0 || endMs < startMs || executionId == null || executionId.isBlank()
                    || durationMs == null || !Double.isFinite(durationMs) || durationMs < 0
                    || Math.abs(endMs - startMs - durationMs) > Math.max(0.000001, Math.ulp(Math.max(startMs, endMs)) * 4)) {
                codes.add("INVALID_SQL_INTERVAL");
            } else if (ownerStartMs == null || ownerDurationMs == null || !Double.isFinite(ownerStartMs)
                    || !Double.isFinite(ownerDurationMs) || ownerStartMs < 0 || ownerDurationMs < 0
                    || !Double.isFinite(ownerStartMs + ownerDurationMs)) codes.add("SQL_OWNER_INTERVAL_UNKNOWN");
            else if (startMs < ownerStartMs || exceedsTimeBoundary(endMs, ownerStartMs + ownerDurationMs)) {
                codes.add("SQL_OUTSIDE_OWNER");
            }
            if (text == null || text.isBlank()) codes.add("SQL_TEXT_NOT_RECORDED");
            if (textTruncated) codes.add("SQL_TEXT_TRUNCATED");
            return new Statement(text, durationMs, startMs, endMs, executionId, batch, textTruncated,
                    List.copyOf(codes), templateKey);
        }
    }

    /** Counts describe retained details, independently of service timing completeness. */
    public record SqlCapture(int capturedExecutions, int capturedIntervals, int capturedTexts, int droppedExecutions,
                             int truncatedTexts, boolean payloadTruncated, int maxPayloadBytes) {
        public boolean partial() {
            return droppedExecutions > 0 || capturedIntervals < capturedExecutions || capturedTexts < capturedExecutions
                    || truncatedTexts > 0 || payloadTruncated;
        }
    }

    /** Coverage and selected examples from an ordinary journal entry. Absent in older payloads. */
    public record SqlSummary(boolean examplesEnabled, int measuredExecutions, int executionsWithoutText,
                             int executionsWithoutTemplateBudget, int trackedTemplates, List<SqlExample> slowSql,
                             RepeatedSql repeatedSql, boolean examplesOmitted) {
        public SqlSummary {
            slowSql = List.copyOf(slowSql);
        }

        public boolean partial() {
            return !examplesEnabled || executionsWithoutText > 0 || executionsWithoutTemplateBudget > 0
                    || examplesOmitted || slowSql.stream().anyMatch(SqlExample::textTruncated)
                    || (repeatedSql != null && repeatedSql.example() != null && repeatedSql.example().textTruncated());
        }
    }

    /** A selected JDBC execution. Span identity refers to a node in the operation tree. */
    public record SqlExample(int ordinal, String spanId, double durationMs, boolean batch, String text,
                             boolean textTruncated, String templateKey, String label) { }

    /** Totals are over captured executions of the template. The example may be omitted by the payload limit. */
    public record RepeatedSql(String templateKey, int count, double totalMs, double maxMs,
                              boolean multipleSpans, SqlExample example) { }

    public record Node(
            String spanId,
            String parentSpanId,
            String name,
            Double startMs,
            Double durationMs,
            Double selfMs,
            SqlStats ownSql,
            SqlStats sql,
            boolean failed,
            boolean complete,
            List<String> limitations,
            List<Statement> statements,
            List<Node> children,
            String entityData,
            Map<String, String> context) {

        public Node(String spanId, String parentSpanId, String name, Double startMs,
                    Double durationMs, Double selfMs, SqlStats ownSql, SqlStats sql,
                    boolean failed, boolean complete, List<String> limitations,
                    List<Statement> statements, List<Node> children, String entityData) {
            this(spanId, parentSpanId, name, startMs, durationMs, selfMs, ownSql, sql,
                    failed, complete, limitations, statements, children, entityData, Map.of());
        }

        public Node {
            limitations = List.copyOf(limitations);
            statements = List.copyOf(statements);
            children = List.copyOf(children);
            context = Map.copyOf(context);
        }
    }
}
