package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetails.Node;
import org.ipro.telemetry.api.OperationDetails.SqlStats;
import org.ipro.telemetry.api.OperationDetails.Statement;

/** One calculation of synchronous tree timing and subtree SQL, before presentation. */
final class OperationDetailsCalculator {

    private OperationDetailsCalculator() { }

    static OperationDetails calculate(Operation operation) {
        Set<Frame> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Computed computed = calculate(operation, operation.startNanos(), null, visited);
        Set<String> limitations = new LinkedHashSet<>(computed.node().limitations());
        if (operation.getDroppedFrames() > 0) {
            limitations.add("FRAME_LIMIT");
        }
        int[] capture = captureCounts(computed.node());
        int dropped = (int) Math.min(Integer.MAX_VALUE, visited.stream().mapToLong(Frame::getDroppedTraceSql).sum());
        var sqlCapture = operation.isTraceActive() || capture[0] > 0 || dropped > 0
                ? new OperationDetails.SqlCapture(capture[0], capture[1], capture[2], dropped, capture[3],
                    false, operation.sqlBudget().limits.payloadBytes()) : null;
        return new OperationDetails(OperationDetails.CURRENT_SCHEMA_VERSION,
                operation.getOperationId(), operation.getTraceId(), operation.getStartedAt(),
                operation.getUser(), operation.getSessionId(), operation.getErrorMessage(),
                operation.getOrigin(), operation.getDroppedFrames(), limitations.isEmpty(),
                List.copyOf(limitations), computed.node(), sqlCapture, null, operation.sessionKey());
    }

    private static int[] captureCounts(Node node) {
        int[] result = new int[4];
        for (Statement sql : node.statements()) {
            result[0]++;
            if (sql.hasInterval()) result[1]++;
            if (sql.text() != null && !sql.text().isBlank()) result[2]++;
            if (sql.textTruncated()) result[3]++;
        }
        for (Node child : node.children()) {
            int[] nested = captureCounts(child);
            for (int i = 0; i < 4; i++) result[i] += nested[i];
        }
        return result;
    }

    private static Computed calculate(Frame frame, long rootStart, String parentId, Set<Frame> visited) {
        if (!visited.add(frame)) {
            Node invalid = new Node(frame.getSpanId(), parentId, frame.getName(), null,
                    millis(frame.getDurationNanos()), null, stats(frame.getSqlCount(),
                    frame.getSqlTotalNanos(), frame.getSqlMaxNanos()), new SqlStats(null, null, null),
                    frame.isFailed(), false, List.of("REPEATED_FRAME"), List.of(), List.of(), null);
            return new Computed(invalid, 0, 0, 0);
        }

        Set<String> ownLimitations = new LinkedHashSet<>(frame.limitations());
        if (!frame.finished()) {
            ownLimitations.add("UNCLOSED_FRAME");
        }
        if (!java.util.Objects.equals(frame.getParentSpanId(), parentId)) {
            ownLimitations.add("INVALID_PARENT");
        }
        if (frame.getDurationNanos() < 0) {
            ownLimitations.add("NEGATIVE_DURATION");
        }

        long childrenNanos = 0;
        long previousEnd = frame.startNanos();
        int sqlCount = frame.getSqlCount();
        long sqlNanos = frame.getSqlTotalNanos();
        long sqlMaxNanos = frame.getSqlMaxNanos();
        List<Node> children = new ArrayList<>();
        Set<String> childLimitations = new LinkedHashSet<>();
        for (Frame child : frame.getChildren()) {
            long offset = child.startNanos() - frame.startNanos();
            if (offset < 0 || child.getDurationNanos() < 0
                    || offset + child.getDurationNanos() > frame.getDurationNanos()) {
                ownLimitations.add("CHILD_OUTSIDE_PARENT");
            }
            if (child.startNanos() < previousEnd) {
                ownLimitations.add("OVERLAPPING_CHILDREN");
            }
            previousEnd = Math.max(previousEnd, child.startNanos() + child.getDurationNanos());
            childrenNanos += child.getDurationNanos();
            Computed nested = calculate(child, rootStart, frame.getSpanId(), visited);
            children.add(nested.node());
            childLimitations.addAll(nested.node().limitations());
            sqlCount += nested.sqlCount();
            sqlNanos += nested.sqlNanos();
            sqlMaxNanos = Math.max(sqlMaxNanos, nested.sqlMaxNanos());
        }

        long selfNanos = frame.getDurationNanos() - childrenNanos;
        if (selfNanos < 0) {
            ownLimitations.add("NEGATIVE_SELF_TIME");
        }
        // Do not hide invalid intervals with max(0, self). A missing child also
        // makes actual self time unknown, although the retained node is readable.
        Double selfMs = ownLimitations.isEmpty() ? millis(selfNanos) : null;
        if (selfMs != null && frame.getSqlTotalNanos() > selfNanos) {
            ownLimitations.add("SQL_EXCEEDS_SELF_TIME");
        }
        Set<String> limitations = new LinkedHashSet<>(ownLimitations);
        if (frame.measurementContextTruncated()) limitations.add("MEASUREMENT_CONTEXT_LIMIT");
        limitations.addAll(childLimitations);
        List<Statement> statements = frame.getTraceSqls().stream()
                .map(sql -> new Statement(sql.sql(), millis(sql.executionNanos()),
                        sql.startNanos() == null ? null : millis(sql.startNanos() - rootStart),
                        sql.endNanos() == null ? null : millis(sql.endNanos() - rootStart),
                        sql.executionId(), sql.batch(), sql.textTruncated(), List.of(), sql.templateKey())
                        .forOwner(millis(frame.startNanos() - rootStart), millis(frame.getDurationNanos()))).toList();
        String entityData = frame instanceof Operation operation
                ? operation.getContextValue(MdcKeys.ENTITY_DATA) : null;
        Node node = new Node(frame.getSpanId(), parentId, frame.getName(),
                millis(frame.startNanos() - rootStart), millis(frame.getDurationNanos()), selfMs,
                stats(frame.getSqlCount(), frame.getSqlTotalNanos(), frame.getSqlMaxNanos()),
                stats(sqlCount, sqlNanos, sqlMaxNanos), frame.isFailed(), limitations.isEmpty(),
                List.copyOf(limitations), statements, children, entityData, frame.measurementContext());
        return new Computed(node, sqlCount, sqlNanos, sqlMaxNanos);
    }

    private static SqlStats stats(int count, long totalNanos, long maxNanos) {
        return new SqlStats(count, millis(totalNanos), millis(maxNanos));
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private record Computed(Node node, int sqlCount, long sqlNanos, long sqlMaxNanos) { }
}
