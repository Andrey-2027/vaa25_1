package org.ipro.telemetry.api;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ipro.telemetry.api.OperationDetails.Node;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationDetails.RepeatedSql;
import org.ipro.telemetry.api.OperationDetails.SqlExample;
import org.ipro.telemetry.api.OperationDetails.SqlStats;
import org.ipro.telemetry.api.OperationDetails.SqlSummary;
import org.ipro.telemetry.api.OperationDetails.Statement;

/** Reads both saved formats; a legacy flat tree never acquires invented parents/self time. */
public final class OperationDetailsReader {

    // Accept the JSON nesting produced by TreeJsonRenderer while keeping the
    // independent limits on the number and depth of service nodes below.
    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(1100).build())
            .build());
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
                    : new ErrorOccurrences.Reference(id, text(json, "operationId"), text(json, "traceId"), Instant.parse(time),
                            text(json,"instanceId")==null && text(json,"runId")==null ? null :
                                    new Origin(text(json,"instanceId"),text(json,"runId"),text(json,"build")));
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
            boolean errorDetailsOmitted = json != null && json.path("errorDetailsOmitted").asBoolean(false);
            if (json == null || !json.isObject()
                    || !(json.has("name") || json.has("durationMs") || json.has("children"))) {
                return errorDetailsOmitted ? unavailable("NOT_OPERATION_PAYLOAD", "ERROR_DETAILS_OMITTED")
                        : unavailable("NOT_OPERATION_PAYLOAD");
            }
            int version = json.has("schemaVersion") ? json.path("schemaVersion").asInt(-1) : 1;
            Set<String> limitations = limitations(json);
            if (errorDetailsOmitted) limitations.add("ERROR_DETAILS_OMITTED");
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
            SqlSummary summary = state.current ? sqlSummary(json.path("sqlSummary"), state) : null;
            if (state.current && json.hasNonNull("sqlSummary") && summary == null) {
                limitations.add("INVALID_SQL_SUMMARY");
            }
            return new OperationDetails(version, text(json, "operationId"), text(json, "traceId"),
                    startedAt, text(json, "user"), text(json, "sessionId"), text(json, "errorMessage"),
                    new Origin(text(json, "instanceId"), text(json, "runId"), text(json, "build")),
                    dropped, state.current && limitations.isEmpty(), List.copyOf(limitations), root,
                    sqlCapture(json, state), summary, sessionKey(json));
        } catch (Exception e) {
            return unavailable("INVALID_PAYLOAD");
        }
    }

    private static UUID sessionKey(JsonNode payload) {
        String value = text(payload, "sessionKey");
        if (value != null && value.length() == 36) {
            try {
                UUID key = UUID.fromString(value);
                return key.toString().equalsIgnoreCase(value) ? key : null;
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }
        return null;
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

    private static SqlSummary sqlSummary(JsonNode json, ReadState state) {
        if (!json.isObject() || !json.path("examplesEnabled").isBoolean()) return null;
        int measured = count(json, "measuredExecutions");
        int withoutText = count(json, "executionsWithoutText");
        int withoutBudget = count(json, "executionsWithoutTemplateBudget");
        int templates = count(json, "trackedTemplates");
        if (measured < 0 || withoutText < 0 || withoutBudget < 0 || templates < 0
                || (long) withoutText + withoutBudget + templates > measured) return null;

        boolean enabled = json.path("examplesEnabled").booleanValue();
        boolean omitted = json.path("examplesOmitted").asBoolean(false);
        List<SqlExample> slow = new ArrayList<>();
        JsonNode savedSlow = json.path("slowSql");
        if (enabled && savedSlow.isArray()) {
            omitted |= savedSlow.size() > 3;
            for (int i = 0; i < Math.min(3, savedSlow.size()); i++) {
                SqlExample example = sqlExample(savedSlow.get(i), state, measured);
                if (example == null || slow.stream().anyMatch(row -> row.ordinal() == example.ordinal())) {
                    omitted = true;
                } else {
                    slow.add(example);
                }
            }
        }
        JsonNode savedRepeat = json.path("repeatedSql");
        RepeatedSql repeated = enabled && !savedRepeat.isMissingNode() && !savedRepeat.isNull()
                ? repeatedSql(savedRepeat, state, measured - withoutText - withoutBudget, measured, slow) : null;
        if (enabled && (!savedSlow.isArray() || (!savedRepeat.isMissingNode() && !savedRepeat.isNull()
                && (repeated == null || repeated.example() == null)))) omitted = true;
        return new SqlSummary(enabled, measured, withoutText, withoutBudget, templates, slow, repeated, omitted);
    }

    private static RepeatedSql repeatedSql(JsonNode json, ReadState state, int trackedExecutions, int measured,
                                           List<SqlExample> slow) {
        String key = text(json, "templateKey");
        int count = count(json, "count");
        Double total = number(json, "totalMs");
        Double max = number(json, "maxMs");
        if (key == null || !SqlTemplateKey.valid(key) || count < 2 || count > trackedExecutions
                || max == null || total == null || max < 0 || max > total) return null;

        SqlExample example;
        if (json.has("exampleOrdinal")) {
            int ordinal = count(json, "exampleOrdinal");
            example = slow.stream().filter(row -> row.ordinal() == ordinal).findFirst().orElse(null);
        } else {
            example = sqlExample(json.path("example"), state, measured);
        }
        if (example != null && (!key.equals(example.templateKey()) || example.durationMs() > max)) example = null;
        return new RepeatedSql(key, count, total, max, json.path("multipleSpans").asBoolean(false), example);
    }

    private static SqlExample sqlExample(JsonNode json, ReadState state, int measured) {
        int ordinal = count(json, "ordinal");
        String spanId = text(json, "spanId");
        Double duration = number(json, "ms");
        if (ordinal < 1 || ordinal > measured || spanId == null || !state.spanIds.contains(spanId)
                || duration == null || duration < 0) return null;
        String sql = text(json, "text");
        String key = text(json, "templateKey");
        boolean truncated = json.path("textTruncated").asBoolean(false);
        if (json.hasNonNull("templateKey") && (key == null || !SqlTemplateKey.valid(key) || sql == null)) return null;
        if (sql != null && sql.length() > READ_SQL_TEXT_LIMIT) {
            int end = READ_SQL_TEXT_LIMIT;
            if (Character.isHighSurrogate(sql.charAt(end - 1))) end--;
            sql = sql.substring(0, end);
            truncated = true;
        }
        String label = text(json, "label");
        if (label != null && label.length() > 240) label = null;
        return new SqlExample(ordinal, spanId, duration, json.path("batch").asBoolean(false), sql, truncated, key, label);
    }

    private static int count(JsonNode json, String key) {
        JsonNode value = json.path(key);
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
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

    private static OperationDetails unavailable(String... reasons) {
        List<String> limitations = List.of(reasons);
        SqlStats unknown = new SqlStats(null, null, null);
        Node root = new Node(null, null, "operation", null, null, null, unknown, unknown,
                false, false, limitations, List.of(), List.of(), null);
        return new OperationDetails(0, null, null, null, null, null, null,
                new Origin(null, null, null), 0, false, limitations, root);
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
