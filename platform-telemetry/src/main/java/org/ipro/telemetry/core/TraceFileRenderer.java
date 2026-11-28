package org.ipro.telemetry.core;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetails.Node;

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

    private static void appendFrame(StringBuilder sb, Node node, int depth) {
        String indent = "  ".repeat(depth);
        sb.append(indent).append(node.name())
                .append("  durationMs=").append(roundMs(node.durationMs()))
                .append("  sqlCount=").append(node.sql().count())
                .append(node.failed() ? "  FAILED" : "")
                .append("  selfMs=").append(node.selfMs() == null ? "unknown" : node.selfMs())
                .append("  ownSqlCount=").append(node.ownSql().count())
                .append(node.complete() ? "" : "  INCOMPLETE " + node.limitations())
                .append('\n');
        for (var statement : node.statements()) {
            sb.append(indent).append("  SQL (")
                    .append(roundMs(statement.durationMs()))
                    .append(" ms): ").append(statement.text()).append('\n');
            sb.append(indent).append("    interval=").append(statement.hasInterval()
                    ? statement.startMs() + ".." + statement.endMs() + " ms" : "unknown")
                    .append(" executionId=").append(statement.executionId()).append(" batch=").append(statement.batch())
                    .append(statement.limitations().isEmpty() ? "" : " " + statement.limitations()).append('\n');
        }
        for (Node child : node.children()) {
            appendFrame(sb, child, depth + 1);
        }
    }

    private static double roundMs(double millis) {
        return Math.round(millis * 100.0) / 100.0;
    }
}
