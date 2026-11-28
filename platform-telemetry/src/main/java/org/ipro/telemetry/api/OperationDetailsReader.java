package org.ipro.telemetry.api;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ipro.telemetry.api.OperationDetails.Node;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationDetails.SqlStats;
import org.ipro.telemetry.api.OperationDetails.Statement;

/** Reads both saved formats; a legacy flat tree never acquires invented parents/self time. */
public final class OperationDetailsReader {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int READ_NODE_LIMIT = 10_000;
    private static final int READ_DEPTH_LIMIT = 500;
    private static final int READ_SQL_LIMIT = 10_000;
    private static final int READ_SQL_TEXT_LIMIT = 65_536;

    private OperationDetailsReader() { }

    /** Returns the saved correlation, which is absent from legacy errors. */
    public static ErrorOccurrences.Reference readOccurrence(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode json = MAPPER.readTree(payload);
            if (json == null || !json.isObject()) {
                return null;
            }
            String id = text(json, "occurrenceId");
            String time = text(json, "occurredAt");
            return id == null || time == null ? null
                    : new ErrorOccurrences.Reference(id, text(json, "operationId"), text(json, "traceId"), Instant.parse(time));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | DateTimeParseException e) {
            return null;
        }
    }

    /** Reads structured errors from both standalone UI records and operation trees. */
    public static ErrorDetails readError(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode json = MAPPER.readTree(payload);
            JsonNode error = json == null ? null : json.get("errorDetails");
            if (error == null || !error.isObject()) {
                return null;
            }
            ErrorDetails details = MAPPER.treeToValue(error, ErrorDetails.class);
            return details.causes().isEmpty() ? null : details;
        } catch (com.fasterxml.jackson.core.JsonProcessingException | RuntimeException e) {
            return null;
        }
    }

    public static OperationDetails read(String payload) {
        if (payload == null || payload.isBlank()) {
            return unavailable("MISSING_PAYLOAD");
        }
        try {
            JsonNode json = MAPPER.readTree(payload);
            if (json == null || !json.isObject()
                    || !(json.has("name") || json.has("durationMs") || json.has("children"))) {
                return unavailable("NOT_OPERATION_PAYLOAD");
            }
            int version = json.has("schemaVersion") ? json.path("schemaVersion").asInt(-1) : 1;
            Set<String> limitations = limitations(json);
            if (version != OperationDetails.CURRENT_SCHEMA_VERSION) {
                limitations.add(version == 1 ? "LEGACY_TREE" : "UNSUPPORTED_SCHEMA_VERSION");
            }
            ReadState state = new ReadState(version);
            Node root = readNode(json, null, 0, state);
            limitations.addAll(root.limitations());
            Instant startedAt = null;
            String started = text(json, "startedAt");
            if (started != null) {
                try {
                    startedAt = Instant.parse(started);
                } catch (DateTimeParseException e) {
                    limitations.add("INVALID_STARTED_AT");
                }
            }
            int dropped = json.path("droppedFrames").asInt(0);
            if (dropped > 0) {
                limitations.add("FRAME_LIMIT");
            }
            if (state.current && (text(json, "operationId") == null || text(json, "instanceId") == null
                    || text(json, "runId") == null || startedAt == null)) {
                limitations.add("MISSING_OPERATION_ORIGIN");
            }
            if (state.current && (!json.path("complete").asBoolean(false) || !root.complete())) {
                limitations.add("INCOMPLETE_DATA");
            }
            return new OperationDetails(version, text(json, "operationId"), text(json, "traceId"),
                    startedAt, text(json, "user"), text(json, "sessionId"), text(json, "errorMessage"),
                    new Origin(text(json, "instanceId"), text(json, "runId"), text(json, "build")),
                    dropped, state.current && limitations.isEmpty(), List.copyOf(limitations), root,
                    sqlCapture(json, state));
        } catch (Exception e) {
            return unavailable("INVALID_PAYLOAD");
        }
    }

    private static Node readNode(JsonNode json, String parentId, int depth, ReadState state) {
        Set<String> limitations = limitations(json);
        boolean current = state.current;
        String spanId = current ? text(json, "spanId") : null;
        String savedParent = current ? text(json, "parentSpanId") : null;
        if (!current) {
            limitations.add(state.version == 1 ? "LEGACY_TREE" : "UNSUPPORTED_SCHEMA_VERSION");
        } else if (spanId == null || !state.spanIds.add(spanId) || !Objects.equals(savedParent, parentId)) {
            limitations.add("INVALID_SPAN_IDENTITY");
        }
        Double duration = number(json, "durationMs");
        Double self = current ? number(json, "selfMs") : null;
        Double start = current ? number(json, "startMs") : null;
        if (duration == null || duration < 0 || (self != null && self < 0)
                || (current && (start == null || start < 0))) {
            limitations.add("INVALID_TIMING");
            self = null;
        }
        List<Node> children = new ArrayList<>();
        JsonNode savedChildren = json.path("children");
        if (savedChildren.isArray()) {
            for (JsonNode child : savedChildren) {
                if (++state.nodes > READ_NODE_LIMIT || depth >= READ_DEPTH_LIMIT) {
                    limitations.add("READ_LIMIT");
                    break;
                }
                if (child.isObject()) {
                    Node nested = readNode(child, spanId, depth + 1, state);
                    children.add(nested);
                    limitations.addAll(nested.limitations());
                } else {
                    limitations.add("INVALID_NODE");
                }
            }
        } else if (!savedChildren.isMissingNode() && !savedChildren.isNull()) {
            limitations.add("INVALID_CHILDREN");
        }
        List<Statement> statements = new ArrayList<>();
        JsonNode sql = json.path("sql");
        if (sql.isArray()) {
            for (JsonNode statement : sql) {
                if (++state.sqlCount > READ_SQL_LIMIT) { state.sqlDropped++; continue; }
                String sqlText = text(statement, "text");
                boolean truncated = statement.path("textTruncated").asBoolean(false);
                if (sqlText != null && sqlText.length() > READ_SQL_TEXT_LIMIT) {
                    int end = READ_SQL_TEXT_LIMIT;
                    if (Character.isHighSurrogate(sqlText.charAt(end - 1))) end--;
                    sqlText = sqlText.substring(0, end); truncated = true;
                }
                var codes = limitations(statement);
                Double sqlStart = current ? number(statement, "startMs") : null;
                Double sqlEnd = current ? number(statement, "endMs") : null;
                String executionId = current ? text(statement, "executionId") : null;
                String templateKey = current ? text(statement, "templateKey") : null;
                if (current && statement.hasNonNull("templateKey") && templateKey == null) {
                    codes.add("INVALID_SQL_TEMPLATE_KEY");
                }
                if (current && ((statement.hasNonNull("startMs") && sqlStart == null)
                        || (statement.hasNonNull("endMs") && sqlEnd == null))) codes.add("INVALID_SQL_INTERVAL");
                if (executionId != null && !state.sqlIds.add(executionId)) codes.add("DUPLICATE_SQL_EXECUTION");
                Statement detail = new Statement(sqlText, number(statement, "ms"), sqlStart, sqlEnd,
                        executionId, statement.path("batch").asBoolean(false), truncated, List.copyOf(codes), templateKey)
                        .forOwner(start, duration);
                statements.add(detail);
                state.retainedSql++;
                if (detail.hasInterval()) state.sqlIntervals++;
                if (detail.text() != null && !detail.text().isBlank()) state.sqlTexts++;
                if (detail.textTruncated()) state.sqlTruncated++;
            }
        }
        SqlStats own = stats(json, current ? "ownSqlCount" : "sqlCount",
                current ? "ownSqlTotalMs" : "sqlTotalMs", current ? "ownSqlMaxMs" : "sqlMaxMs");
        SqlStats total = current ? stats(json, "sqlCount", "sqlTotalMs", "sqlMaxMs")
                : new SqlStats(null, null, null);
        if (current && (invalidStats(own) || invalidStats(total))) {
            limitations.add("INVALID_SQL_STATS");
        }
        if (current && (!json.path("complete").asBoolean(false) || self == null
                || own.count() == null || total.count() == null)) {
            limitations.add("INCOMPLETE_DATA");
        }
        JsonNode entityData = json.get("entityData");
        java.util.Map<String, String> context = new java.util.LinkedHashMap<>();
        if (json.path("context").isObject()) {
            json.path("context").properties().forEach(entry -> {
                if (entry.getValue().isTextual()) context.put(entry.getKey(), entry.getValue().asText());
            });
        }
        return new Node(spanId, savedParent, text(json, "name"),
                start, duration, self, own, total,
                json.path("failed").asBoolean(false), current && limitations.isEmpty(),
                List.copyOf(limitations), statements, children,
                entityData == null || entityData.isNull() ? null
                        : entityData.isTextual() ? entityData.asText() : entityData.toString(), context);
    }

    private static SqlStats stats(JsonNode json, String countKey, String totalKey, String maxKey) {
        JsonNode count = json.get(countKey);
        return new SqlStats(count != null && count.isIntegralNumber() && count.canConvertToInt()
                && count.intValue() >= 0 ? count.intValue() : null,
                number(json, totalKey), number(json, maxKey));
    }

    private static OperationDetails.SqlCapture sqlCapture(JsonNode json, ReadState state) {
        JsonNode capture = json.path("sqlCapture");
        if (!capture.isObject() && state.retainedSql == 0 && state.sqlDropped == 0) return null;
        int dropped = Math.max(0, capture.path("droppedExecutions").asInt(0));
        boolean inconsistent = capture.isObject() && (
                capture.path("capturedExecutions").asInt(-1) != state.retainedSql + state.sqlDropped
                || capture.path("capturedIntervals").asInt(-1) != state.sqlIntervals
                || capture.path("capturedTexts").asInt(-1) != state.sqlTexts
                || capture.path("truncatedTexts").asInt(-1) != state.sqlTruncated);
        return new OperationDetails.SqlCapture(state.retainedSql, state.sqlIntervals, state.sqlTexts,
                (int) Math.min(Integer.MAX_VALUE, (long) dropped + state.sqlDropped), state.sqlTruncated,
                capture.path("payloadTruncated").asBoolean(false) || state.sqlDropped > 0 || inconsistent,
                Math.max(4096, capture.path("maxPayloadBytes").asInt(TraceLimits.DEFAULT.payloadBytes())));
    }

    private static boolean invalidStats(SqlStats stats) {
        return stats.count() == null || stats.totalMs() == null || stats.maxMs() == null
                || stats.totalMs() < 0 || stats.maxMs() < 0 || stats.maxMs() > stats.totalMs();
    }

    private static String text(JsonNode json, String key) {
        JsonNode value = json.get(key);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static Double number(JsonNode json, String key) {
        JsonNode value = json.get(key);
        return value != null && value.isNumber() && Double.isFinite(value.doubleValue())
                ? value.doubleValue() : null;
    }

    private static Set<String> limitations(JsonNode json) {
        Set<String> result = new LinkedHashSet<>();
        JsonNode values = json.path("limitations");
        if (values.isArray()) {
            values.forEach(value -> { if (value.isTextual()) result.add(value.asText()); });
        }
        return result;
    }

    private static OperationDetails unavailable(String reason) {
        SqlStats unknown = new SqlStats(null, null, null);
        Node root = new Node(null, null, "operation", null, null, null, unknown, unknown,
                false, false, List.of(reason), List.of(), List.of(), null);
        return new OperationDetails(0, null, null, null, null, null, null,
                new Origin(null, null, null), 0, false, List.of(reason), root);
    }

    private static final class ReadState {
        private final boolean current;
        private final int version;
        private final Set<String> spanIds = new HashSet<>();
        private final Set<String> sqlIds = new HashSet<>();
        private int sqlCount, sqlDropped, retainedSql, sqlIntervals, sqlTexts, sqlTruncated;
        private int nodes = 1;

        private ReadState(int version) {
            this.version = version;
            this.current = version == OperationDetails.CURRENT_SCHEMA_VERSION;
        }
    }
}
