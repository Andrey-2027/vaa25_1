package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetails.Node;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSON-представление дерева фреймов — payload_json записи operation_log
 * (читается UI журнала, этап 9). Формат:
 * <pre>
 * {"name":"op","durationMs":..,"sqlCount":..,"sqlTotalMs":..,"sqlMaxMs":..,
 *  "failed":false,"droppedFrames":0,"children":[{"name":"svc.m()",...}]}
 * </pre>
 * При {@code includeSql=true} (L2-трасса) в каждый фрейм добавляется
 * список выполненных SQL: {"sql":[{"text":"select ..","ms":..},...]}.
 * В версии 2 sqlCount/sqlTotalMs/sqlMaxMs относятся ко всему поддереву;
 * ownSql* хранят только SQL самого узла. Поля старой формы сохранены для UI.
 */
public final class TreeJsonRenderer {

    private static final ObjectMapper mapper = new ObjectMapper();

    private TreeJsonRenderer() {
    }

    public static String render(Operation operation) {
        return render(operation, false);
    }

    public static String render(Operation operation, boolean includeSql) {
        return render(OperationDetailsCalculator.calculate(operation), includeSql, operation.errorDetails(), operation.occurrence());
    }

    static String render(OperationDetails details, boolean includeSql, ErrorDetails error,
                         ErrorOccurrences.Reference occurrence) {
        try {
            int limit = details.sqlCapture() == null ? org.ipro.telemetry.api.TraceLimits.DEFAULT.payloadBytes()
                    : details.sqlCapture().maxPayloadBytes();
            boolean[] shortened = {false};
            Map<String, Object> map = toMap(details.root(), includeSql, limit, shortened);
            map.put("schemaVersion", details.schemaVersion());
            map.put("operationId", details.operationId());
            map.put("traceId", details.traceId());
            if (occurrence != null) {
                map.put("occurrenceId", occurrence.occurrenceId());
                map.put("occurredAt", occurrence.occurredAt().toString());
            }
            map.put("user", bounded(details.user(), 256, shortened));
            map.put("sessionId", bounded(details.sessionId(), 256, shortened));
            map.put("errorMessage", bounded(details.errorMessage(), 4000, shortened));
            if (error != null) map.put("errorDetails", error);
            map.put("startedAt", details.startedAt() == null ? null : details.startedAt().toString());
            map.put("instanceId", bounded(details.origin().instanceId(), 256, shortened));
            map.put("runId", bounded(details.origin().runId(), 256, shortened));
            map.put("build", bounded(details.origin().build(), 256, shortened));
            map.put("droppedFrames", details.droppedFrames());
            map.put("complete", details.complete());
            map.put("limitations", details.limitations());
            if (includeSql && details.sqlCapture() != null) {
                var capture = details.sqlCapture();
                Map<String, Object> saved = new LinkedHashMap<>();
                saved.put("capturedExecutions", capture.capturedExecutions());
                saved.put("capturedIntervals", capture.capturedIntervals());
                saved.put("capturedTexts", capture.capturedTexts());
                saved.put("droppedExecutions", capture.droppedExecutions());
                saved.put("truncatedTexts", capture.truncatedTexts());
                saved.put("payloadTruncated", capture.payloadTruncated());
                saved.put("maxPayloadBytes", limit); map.put("sqlCapture", saved);
            }
            return TracePayloadWriter.write(mapper, map, limit, shortened[0]);
        } catch (Exception e) {
            return "{\"error\":\"tree json failed\"}";
        }
    }

    private static Map<String, Object> toMap(Node node, boolean includeSql, int limit, boolean[] shortened) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("spanId", node.spanId());
        map.put("parentSpanId", node.parentSpanId());
        map.put("name", bounded(node.name(), 256, shortened));
        if (!node.context().isEmpty()) {
            Map<String, String> context = new LinkedHashMap<>();
            node.context().forEach((key, value) -> {
                if (context.size() >= 32 || key.length() > 128) { shortened[0] = true; return; }
                context.put(key, bounded(value, 1024, shortened));
            });
            map.put("context", context);
        }
        map.put("startMs", node.startMs());
        map.put("durationMs", node.durationMs());
        map.put("selfMs", node.selfMs());
        map.put("ownSqlCount", node.ownSql().count());
        map.put("ownSqlTotalMs", node.ownSql().totalMs());
        map.put("ownSqlMaxMs", node.ownSql().maxMs());
        map.put("sqlCount", node.sql().count());
        map.put("sqlTotalMs", node.sql().totalMs());
        map.put("sqlMaxMs", node.sql().maxMs());
        map.put("failed", node.failed());
        map.put("complete", node.complete());
        map.put("limitations", node.limitations());
        if (node.entityData() != null) {
            if (node.entityData().length() > limit / 8) {
                shortened[0] = true;
            } else {
            try {
                map.put("entityData", mapper.readTree(node.entityData()));
            } catch (Exception e) {
                map.put("entityData", node.entityData());
            }
            }
        }
        if (includeSql && !node.statements().isEmpty()) {
            List<Map<String, Object>> sqls = new ArrayList<>();
            for (var statement : node.statements()) {
                Map<String, Object> sqlMap = new LinkedHashMap<>();
                sqlMap.put("text", statement.text());
                sqlMap.put("ms", statement.durationMs());
                sqlMap.put("startMs", statement.startMs()); sqlMap.put("endMs", statement.endMs());
                sqlMap.put("executionId", statement.executionId()); sqlMap.put("batch", statement.batch());
                sqlMap.put("textTruncated", statement.textTruncated()); sqlMap.put("limitations", statement.limitations());
                if (statement.templateKey() != null) sqlMap.put("templateKey", statement.templateKey());
                sqls.add(sqlMap);
            }
            map.put("sql", sqls);
        }
        List<Map<String, Object>> children = new ArrayList<>();
        for (Node child : node.children()) {
            children.add(toMap(child, includeSql, limit, shortened));
        }
        map.put("children", children);
        return map;
    }

    private static String bounded(String text, int length, boolean[] shortened) {
        String value = SqlCaptureBudget.truncate(text, length);
        if (text != null && value.length() != text.length()) shortened[0] = true;
        return value;
    }

}
