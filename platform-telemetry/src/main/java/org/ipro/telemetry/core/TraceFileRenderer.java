package org.ipro.telemetry.core;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetails.Node;
import org.ipro.telemetry.api.OperationTimeline;

/**
 * Человекочитаемый trace-файл (L2): шапка операции + дерево фреймов
 * с текстами и временем SQL-стейтментов.
 */
public final class TraceFileRenderer {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
                    .withZone(ZoneId.systemDefault());

    private TraceFileRenderer() {
    }

    public static String render(Operation operation) {
        OperationDetails details = OperationDetailsCalculator.calculate(operation);
        StringBuilder sb = new StringBuilder(1024);
        sb.append("TRACE traceId=").append(operation.getTraceId())
                .append(" user=").append(operation.getUser())
                .append("\n  started: ").append(TIME.format(operation.getStartedAt()))
                .append("\n  operation: ").append(operation.getName())
                .append("  durationMs=").append(roundMs(details.root().durationMs()))
                .append("  sqlCount=").append(details.root().sql().count());
        String entity = operation.getContextValue(MdcKeys.ENTITY);
        String entityId = operation.getContextValue(MdcKeys.ENTITY_ID);
        if (entity != null) {
            sb.append("  entity=").append(entity);
        }
        if (entityId != null) {
            sb.append("  entityId=").append(entityId);
        }
        sb.append("\n  operationId=").append(details.operationId())
                .append("  instanceId=").append(details.origin().instanceId())
                .append("  runId=").append(details.origin().runId());
        if (details.sessionKey() != null) sb.append("  sessionKey=").append(details.sessionKey());
        if (details.origin().build() != null) {
            sb.append("  build=").append(details.origin().build());
        }
        sb.append('\n');
        if (details.sqlCapture() != null) sb.append("  SQL capture: ").append(details.sqlCapture()).append('\n');
        if (operation.getErrorMessage() != null) {
            sb.append("  ERROR: ").append(operation.getErrorMessage()).append('\n');
        }
        appendFrame(sb, details.root(), 1);
        String entityData = operation.getContextValue(MdcKeys.ENTITY_DATA);
        if (entityData != null) {
            sb.append("\n  entityData: ").append(entityData).append('\n');
        }
        return sb.toString();
    }

    static String renderSaved(OperationDetails details, ErrorDetails error, ErrorOccurrences.Reference occurrence) {
        var root = details.root();
        var coverage = OperationTimeline.from(details).coverage();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("TRACE traceId=").append(known(details.traceId())).append(" user=").append(known(details.user()))
                .append("\n  startedAt=").append(known(details.startedAt()))
                .append("  schemaVersion=").append(details.schemaVersion())
                .append("\n  operationId=").append(known(details.operationId()))
                .append("  instanceId=").append(known(details.origin().instanceId()))
                .append("  runId=").append(known(details.origin().runId()))
                .append("  build=").append(known(details.origin().build()))
                .append("\n  complete=").append(details.complete())
                .append("  droppedFrames=").append(details.droppedFrames())
                .append("  limitations=").append(details.limitations())
                .append("\n  JDBC measured=").append(known(coverage.measured()))
                .append("  saved=").append(coverage.saved())
                .append("  withIntervals=").append(coverage.withIntervals())
                .append("  positioned=").append(coverage.positioned())
                .append("  withText=").append(coverage.withText())
                .append("  missingDetails=").append(known(coverage.missingDetails()))
                .append("  truncatedTexts=").append(coverage.truncatedTexts())
                .append("  partial=").append(coverage.partial()).append('\n');
        if (details.sessionKey() != null) sb.append("  sessionKey=").append(details.sessionKey()).append('\n');
        if (occurrence != null) sb.append("  occurrenceId=").append(occurrence.occurrenceId()).append('\n');
        if (details.errorMessage() != null) sb.append("  ERROR: ").append(details.errorMessage()).append('\n');
        if (error != null) {
            if (error.diagnosticCode() != null) sb.append("  ").append(error.codeSource()).append('=')
                    .append(error.diagnosticCode()).append('\n');
            if (error.location() != null) sb.append("  location=").append(error.location().className()).append('.')
                    .append(error.location().methodName()).append('\n');
            for (var cause : error.causes()) {
                sb.append("  ").append(cause.type()).append(": ").append(known(cause.message())).append('\n');
                cause.stack().forEach(frame -> sb.append("    ").append(frame).append('\n'));
            }
            if (error.causesTruncated() || error.stackTruncated() || error.textTruncated() || error.causeCycle()) {
                sb.append("  Error details partial\n");
            }
        }
        appendFrame(sb, root, 1, true);
        return sb.toString();
    }

    private static void appendFrame(StringBuilder sb, Node node, int depth) {
        appendFrame(sb, node, depth, false);
    }

    private static void appendFrame(StringBuilder sb, Node node, int depth, boolean saved) {
        String indent = "  ".repeat(depth);
        sb.append(indent).append(saved ? known(node.name()) : node.name())
                .append("  durationMs=").append(duration(node.durationMs(), saved))
                .append("  sqlCount=").append(known(node.sql().count()))
                .append(node.failed() ? "  FAILED" : "")
                .append("  selfMs=").append(known(node.selfMs()))
                .append("  ownSqlCount=").append(known(node.ownSql().count()))
                .append(node.complete() ? "" : "  INCOMPLETE " + node.limitations())
                .append('\n');
        if (saved) {
            sb.append(indent).append("  spanId=").append(known(node.spanId()))
                    .append("  startMs=").append(known(node.startMs()))
                    .append("  sqlTotalMs=").append(known(node.sql().totalMs()))
                    .append("  sqlMaxMs=").append(known(node.sql().maxMs()))
                    .append("  ownSqlTotalMs=").append(known(node.ownSql().totalMs()))
                    .append("  ownSqlMaxMs=").append(known(node.ownSql().maxMs())).append('\n');
            node.context().forEach((key, value) -> sb.append(indent).append("  ").append(key).append('=').append(value).append('\n'));
            if (node.entityData() != null) sb.append(indent).append("  entityData: ").append(node.entityData()).append('\n');
        }
        for (var statement : node.statements()) {
            sb.append(indent).append("  SQL (")
                    .append(duration(statement.durationMs(), saved))
                    .append(" ms): ").append(saved ? known(statement.text()) : statement.text()).append('\n');
            sb.append(indent).append("    interval=").append(statement.hasInterval()
                    ? statement.startMs() + ".." + statement.endMs() + " ms" : "unknown")
                    .append(" executionId=").append(saved ? known(statement.executionId()) : statement.executionId())
                    .append(" batch=").append(statement.batch())
                    .append(statement.limitations().isEmpty() ? "" : " " + statement.limitations());
            if (saved && statement.templateKey() != null) sb.append(" templateKey=").append(statement.templateKey());
            sb.append('\n');
        }
        for (Node child : node.children()) {
            appendFrame(sb, child, depth + 1, saved);
        }
    }

    private static Object duration(Double millis, boolean saved) {
        return saved || millis == null ? known(millis) : roundMs(millis);
    }

    private static Object known(Object value) {
        return value == null ? "unknown" : value;
    }

    private static double roundMs(double millis) {
        return Math.round(millis * 100.0) / 100.0;
    }
}
