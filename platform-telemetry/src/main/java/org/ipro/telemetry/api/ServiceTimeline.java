package org.ipro.telemetry.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Verified positions of retained synchronous service calls; never recalculates total/self/SQL. */
public record ServiceTimeline(Double durationMs, boolean available, boolean complete,
                              List<String> limitations, Interval root) {
    static final List<String> INCOMPLETE_TREE = List.of("FRAME_LIMIT", "READ_LIMIT", "REPEATED_FRAME",
            "UNBALANCED_FRAMES", "INVALID_NODE", "INVALID_CHILDREN");

    public ServiceTimeline { limitations = List.copyOf(limitations); }

    /** Children correspond to the source node's children, in their original order. */
    public record Interval(Double startMs, Double endMs, boolean drawable,
                           List<String> limitations, List<Interval> children) {
        public Interval {
            limitations = List.copyOf(limitations);
            children = List.copyOf(children);
        }
    }

    public static ServiceTimeline from(OperationDetails details) {
        Objects.requireNonNull(details);
        boolean current = details.schemaVersion() == OperationDetails.CURRENT_SCHEMA_VERSION;
        Set<String> limitations = new LinkedHashSet<>();
        if (!current) return new ServiceTimeline(null, false, false,
                List.of("TIMELINE_UNAVAILABLE"), unknown(details.root()));
        // The saved limitations can include a descendant's unclosed frame. Without a per-node
        // closed marker, conservatively retain the numerical tree instead of inventing an end.
        boolean closed = !details.root().limitations().contains("UNCLOSED_FRAME")
                && !details.limitations().contains("UNCLOSED_FRAME");
        if (!closed) limitations.add("TIMELINE_UNCLOSED");
        Interval root = read(details.root(), null, null, closed, new HashSet<>(), limitations);
        for (String code : INCOMPLETE_TREE) {
            if (details.limitations().contains(code) || details.root().limitations().contains(code)) limitations.add(code);
        }
        if (details.droppedFrames() > 0) limitations.add("FRAME_LIMIT");
        boolean available = current && closed && root.drawable();
        return new ServiceTimeline(available ? details.root().durationMs() : null,
                available, available && limitations.isEmpty(), List.copyOf(limitations), root);
    }

    private static Interval unknown(OperationDetails.Node node) {
        return new Interval(null, null, false, List.of("TIMELINE_UNAVAILABLE"),
                node.children().stream().map(ServiceTimeline::unknown).toList());
    }

    private static Interval read(OperationDetails.Node node, Interval parent, String parentId, boolean allowed,
                                 Set<String> seen, Set<String> all) {
        Set<String> local = new LinkedHashSet<>();
        Double start = node.startMs();
        Double duration = node.durationMs();
        Double end = validNumber(start) && validNumber(duration) ? start + duration : null;
        boolean valid = validNumber(end);
        if (!valid) local.add("TIMELINE_INVALID_INTERVAL");
        if (parent == null && valid && start != 0.0) {
            valid = false; local.add("TIMELINE_ROOT_OFFSET");
        }
        if (node.spanId() == null || !seen.add(node.spanId()) || !Objects.equals(node.parentSpanId(), parentId)) {
            valid = false; local.add("TIMELINE_INVALID_IDENTITY");
        }
        if (parent != null && !parent.drawable()) local.add("TIMELINE_PARENT_UNAVAILABLE");
        if (parent != null && valid && parent.drawable()
                && (start < parent.startMs() || OperationDetails.exceedsTimeBoundary(end, parent.endMs()))) {
            valid = false; local.add("TIMELINE_OUTSIDE_PARENT");
        }
        boolean drawable = allowed && valid;
        Interval bounds = new Interval(start, end, drawable, List.copyOf(local), List.of());
        List<Interval> children = new ArrayList<>();
        for (OperationDetails.Node child : node.children()) {
            children.add(read(child, bounds, node.spanId(), drawable, seen, all));
        }
        // Detect overlap without changing timestamps or summing nested bars.
        double previousEnd = -1;
        for (Interval child : children.stream().filter(Interval::drawable)
                .sorted(Comparator.comparingDouble(Interval::startMs)).toList()) {
            if (child.endMs() > child.startMs() && OperationDetails.exceedsTimeBoundary(previousEnd, child.startMs())) {
                local.add("TIMELINE_OVERLAP");
            }
            previousEnd = Math.max(previousEnd, child.endMs());
        }
        all.addAll(local);
        return new Interval(start, end, drawable, List.copyOf(local), children);
    }

    private static boolean validNumber(Double value) {
        return value != null && Double.isFinite(value) && value >= 0;
    }
}
