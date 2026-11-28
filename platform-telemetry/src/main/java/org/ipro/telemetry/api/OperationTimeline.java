package org.ipro.telemetry.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.DoubleSummaryStatistics;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.ipro.telemetry.api.OperationDetails.Node;
import org.ipro.telemetry.api.OperationDetails.Statement;
import org.ipro.telemetry.api.ServiceTimeline.Interval;

import static org.ipro.telemetry.api.OperationDetails.exceedsTimeBoundary;

/** Derived synchronous timing breakdown. The source operation retains its measured counters. */
public record OperationTimeline(ServiceTimeline services, Breakdown root, SqlCoverage coverage) {
    public OperationTimeline(ServiceTimeline services, Breakdown root) {
        this(services, root, operationCoverage(root, null, null));
    }

    /** A range in milliseconds from the start of the operation. Gaps have positive length. */
    public record Range(double startMs, double endMs) { }

    /** SQL within a single owning node, ordered by verified start and then registration order. */
    public record SqlBreakdown(List<SqlGroup> groups, List<Statement> ungroupedExecutions, SqlCoverage coverage) {
        public SqlBreakdown {
            groups = List.copyOf(groups);
            ungroupedExecutions = List.copyOf(ungroupedExecutions);
        }

        public SqlBreakdown(List<SqlGroup> groups, List<Statement> ungroupedExecutions) {
            this(groups, ungroupedExecutions, retainedCoverage(groups, ungroupedExecutions));
        }
    }

    /** Counts of recorded SQL, independent of service timing and of how many intervals can be drawn. */
    public record SqlCoverage(Integer measured, int saved, int withIntervals, int positioned, int withText,
                              Integer missingDetails, int truncatedTexts, boolean limited) {
        public boolean partial() {
            return limited || measured == null || measured != saved || positioned != saved
                    || withText != saved || truncatedTexts > 0 || (missingDetails != null && missingDetails > 0);
        }
    }

    /**
     * One retained template under its owning node. Only executions with verified positions are
     * segments. The range spans those segments, including gaps. A missing duration makes the
     * group's duration aggregates unknown. Partial groups describe only the retained data.
     */
    public record SqlGroup(String templateKey, List<Statement> executions, List<Statement> segments,
                           Double sumMs, Double maxMs, Range range, boolean partial) {
        public SqlGroup {
            executions = List.copyOf(executions);
            segments = List.copyOf(segments);
        }

        public int count() { return executions.size(); }

        public Double rangeMs() { return range == null ? null : range.endMs() - range.startMs(); }
    }

    /**
     * Service gaps exclude immediate children. Uncovered ranges also exclude positioned own JDBC.
     * A breakdown can be available with missing JDBC positions; uncovered time then includes any
     * unrecorded executions. When unavailable, only independently verified service gaps remain.
     * Children correspond to the source children in their original order.
     */
    public record Breakdown(boolean available, List<String> limitations, List<Range> serviceGaps,
                            List<Statement> positionedSql, List<Range> uncovered, List<Breakdown> children,
                            SqlBreakdown sql) {
        public Breakdown {
            limitations = List.copyOf(limitations);
            serviceGaps = List.copyOf(serviceGaps);
            positionedSql = List.copyOf(positionedSql);
            uncovered = List.copyOf(uncovered);
            children = List.copyOf(children);
        }

        public Breakdown(boolean available, List<String> limitations, List<Range> serviceGaps,
                         List<Statement> positionedSql, List<Range> uncovered, List<Breakdown> children) {
            this(available, limitations, serviceGaps, positionedSql, uncovered, children,
                    new SqlBreakdown(List.of(), positionedSql));
        }
    }

    public static OperationTimeline from(OperationDetails details) {
        ServiceTimeline services = ServiceTimeline.from(details);
        List<String> unlocatedTreeIssues = services.limitations().stream()
                .filter(ServiceTimeline.INCOMPLETE_TREE::contains)
                .filter(code -> !details.root().limitations().contains(code))
                .toList();
        Set<String> duplicateExecutions = new HashSet<>();
        collectDuplicateExecutions(details.root(), new HashSet<>(), duplicateExecutions);
        Breakdown root = calculate(details.root(), services.root(), duplicateExecutions, unlocatedTreeIssues,
                services.available() ? List.of() : services.limitations());
        Integer measured = details.schemaVersion() == OperationDetails.CURRENT_SCHEMA_VERSION
                ? details.root().sql().count() : null;
        return new OperationTimeline(services, root, operationCoverage(root, measured, details.sqlCapture()));
    }

    private static Breakdown calculate(Node node, Interval interval, Set<String> duplicateExecutions,
                                       List<String> unlocatedTreeIssues, List<String> unavailableReasons) {
        Set<String> limitations = new LinkedHashSet<>(interval.limitations());
        limitations.addAll(unlocatedTreeIssues);
        limitations.addAll(unavailableReasons);
        node.limitations().stream().filter(ServiceTimeline.INCOMPLETE_TREE::contains).forEach(limitations::add);

        List<Breakdown> children = new ArrayList<>();
        for (int i = 0; i < node.children().size(); i++) {
            Interval child = interval.children().get(i);
            children.add(calculate(node.children().get(i), child, duplicateExecutions, unlocatedTreeIssues, List.of()));
            if (!child.drawable()) limitations.addAll(child.limitations());
        }
        if (!interval.drawable() || !limitations.isEmpty()) {
            return new Breakdown(false, List.copyOf(limitations), List.of(), List.of(), List.of(), children,
                    groupSql(node, interval, duplicateExecutions, List.of()));
        }

        Range bounds = new Range(interval.startMs(), interval.endMs());
        List<Range> childRanges = interval.children().stream()
                .filter(child -> child.endMs() > child.startMs())
                .map(child -> new Range(child.startMs(), child.endMs()))
                .sorted(Comparator.comparingDouble(Range::startMs))
                .toList();
        List<Range> serviceGaps = subtract(bounds, childRanges);
        List<Statement> sql = positionSql(node, childRanges, duplicateExecutions, limitations);
        if (!limitations.stream().allMatch("SQL_INTERVAL_NOT_RECORDED"::equals)) {
            return new Breakdown(false, List.copyOf(limitations), serviceGaps, List.of(), List.of(), children,
                    groupSql(node, interval, duplicateExecutions, List.of()));
        }
        Integer measuredSql = node.ownSql() == null ? null : node.ownSql().count();
        if (measuredSql == null || measuredSql != sql.size()) {
            limitations.add("SQL_INTERVALS_INCOMPLETE");
        }
        List<Range> occupied = new ArrayList<>(childRanges);
        for (Statement statement : sql) {
            if (statement.endMs() > statement.startMs()) occupied.add(new Range(statement.startMs(), statement.endMs()));
        }
        occupied.sort(Comparator.comparingDouble(Range::startMs));
        return new Breakdown(true, List.copyOf(limitations), serviceGaps, sql, subtract(bounds, occupied), children,
                groupSql(node, interval, duplicateExecutions, sql));
    }

    private static SqlBreakdown groupSql(Node node, Interval interval, Set<String> duplicates,
                                         List<Statement> positioned) {
        Set<String> positionedIds = new HashSet<>();
        for (Statement statement : positioned) positionedIds.add(statement.executionId());
        List<Statement> ordered = new ArrayList<>(positioned);
        for (Statement statement : node.statements()) {
            if (!positionedIds.contains(statement.executionId())) {
                ordered.add(statement.forOwner(node.startMs(), node.durationMs()));
            }
        }
        Integer measured = node.ownSql() == null ? null : node.ownSql().count();
        var counts = new SqlCounts();
        for (Statement statement : ordered) counts.add(statement, !duplicates.contains(statement.executionId()));
        counts.positioned = positioned.size();
        SqlCoverage coverage = counts.coverage(measured, null, false);

        if (interval.limitations().contains("TIMELINE_UNAVAILABLE")
                || interval.limitations().contains("TIMELINE_INVALID_IDENTITY")) {
            return new SqlBreakdown(List.of(), ordered, coverage);
        }
        var byKey = new LinkedHashMap<String, List<Statement>>();
        List<Statement> ungrouped = new ArrayList<>();
        for (Statement statement : ordered) {
            if (statement.templateKey() == null || duplicates.contains(statement.executionId())) {
                ungrouped.add(statement);
            } else {
                byKey.computeIfAbsent(statement.templateKey(), key -> new ArrayList<>()).add(statement);
            }
        }
        boolean partial = measured == null || measured != ordered.size() || !ungrouped.isEmpty();
        List<SqlGroup> groups = byKey.entrySet().stream()
                .map(entry -> summarize(entry.getKey(), entry.getValue(), positionedIds, partial))
                .toList();
        return new SqlBreakdown(groups, ungrouped, coverage);
    }

    private static SqlCoverage retainedCoverage(List<SqlGroup> groups, List<Statement> ungroupedExecutions) {
        var counts = new SqlCounts();
        for (SqlGroup group : groups) {
            for (Statement execution : group.executions()) counts.add(execution, true);
            counts.positioned += group.segments().size();
        }
        for (Statement execution : ungroupedExecutions) {
            counts.add(execution, true);
            if (execution.hasInterval()) counts.positioned++;
        }
        return counts.coverage(null, null, false);
    }

    private static SqlCoverage operationCoverage(Breakdown root, Integer measured, OperationDetails.SqlCapture capture) {
        var counts = new SqlCounts();
        counts.add(root);
        return counts.coverage(measured, capture == null ? null : capture.droppedExecutions(),
                capture != null && capture.payloadTruncated());
    }

    private static final class SqlCounts {
        private int saved;
        private int intervals;
        private int positioned;
        private int texts;
        private int truncated;

        private void add(Statement statement, boolean unique) {
            saved++;
            if (unique && statement.hasInterval()) intervals++;
            if (statement.text() != null && !statement.text().isBlank()) texts++;
            if (statement.textTruncated()) truncated++;
        }

        private void add(Breakdown node) {
            SqlCoverage coverage = node.sql().coverage();
            saved += coverage.saved();
            intervals += coverage.withIntervals();
            positioned += coverage.positioned();
            texts += coverage.withText();
            truncated += coverage.truncatedTexts();
            for (Breakdown child : node.children()) add(child);
        }

        private SqlCoverage coverage(Integer measured, Integer reportedMissing, boolean limited) {
            Integer missing = measured != null && measured >= saved ? measured - saved : null;
            if (reportedMissing != null && reportedMissing > 0) {
                missing = missing == null ? reportedMissing : Math.max(missing, reportedMissing);
            }
            return new SqlCoverage(measured, saved, intervals, positioned, texts, missing, truncated, limited);
        }
    }

    private static SqlGroup summarize(String key, List<Statement> executions, Set<String> positionedIds,
                                      boolean partial) {
        List<Statement> segments = new ArrayList<>();
        DoubleSummaryStatistics durations = new DoubleSummaryStatistics();
        double end = 0;
        for (Statement execution : executions) {
            Double duration = execution.durationMs();
            if (duration != null && Double.isFinite(duration) && duration >= 0) durations.accept(duration);
            if (positionedIds.contains(execution.executionId())) {
                segments.add(execution);
                end = Math.max(end, execution.endMs());
            }
        }
        boolean durationsKnown = durations.getCount() == executions.size();
        Double sum = durationsKnown && Double.isFinite(durations.getSum()) ? durations.getSum() : null;
        Double max = durationsKnown ? durations.getMax() : null;
        Range range = segments.isEmpty() ? null : new Range(segments.getFirst().startMs(), end);
        return new SqlGroup(key, executions, segments, sum, max, range,
                partial || sum == null || segments.size() < executions.size());
    }

    private static List<Statement> positionSql(Node node, List<Range> children, Set<String> duplicateExecutions,
                                               Set<String> limitations) {
        List<Statement> positioned = new ArrayList<>();
        for (Statement statement : node.statements()) {
            Statement checked = statement.forOwner(node.startMs(), node.durationMs());
            if (duplicateExecutions.contains(checked.executionId())) {
                limitations.add("DUPLICATE_SQL_EXECUTION");
            } else if (checked.hasInterval()) {
                positioned.add(checked);
            } else {
                checked.limitations().stream().filter(Statement::limitsInterval).forEach(limitations::add);
            }
        }
        positioned.sort(Comparator.comparingDouble(Statement::startMs));

        int nextChild = 0;
        double previousSqlEnd = -1;
        for (Statement statement : positioned) {
            while (nextChild < children.size()
                    && !exceedsTimeBoundary(children.get(nextChild).endMs(), statement.startMs())) {
                nextChild++;
            }
            if (nextChild < children.size()
                    && exceedsTimeBoundary(statement.endMs(), children.get(nextChild).startMs())) {
                limitations.add("SQL_OVERLAPS_CHILD");
            }
            if (statement.endMs() > statement.startMs()) {
                if (exceedsTimeBoundary(previousSqlEnd, statement.startMs())) limitations.add("SQL_INTERVAL_OVERLAP");
                previousSqlEnd = Math.max(previousSqlEnd, statement.endMs());
            }
        }
        return positioned;
    }

    private static List<Range> subtract(Range bounds, List<Range> occupied) {
        List<Range> gaps = new ArrayList<>();
        double cursor = bounds.startMs();
        for (Range range : occupied) {
            if (exceedsTimeBoundary(range.startMs(), cursor)) gaps.add(new Range(cursor, range.startMs()));
            cursor = Math.max(cursor, range.endMs());
        }
        if (exceedsTimeBoundary(bounds.endMs(), cursor)) gaps.add(new Range(cursor, bounds.endMs()));
        return gaps;
    }

    private static void collectDuplicateExecutions(Node node, Set<String> seen, Set<String> duplicates) {
        for (Statement statement : node.statements()) {
            String id = statement.executionId();
            if (id != null && !id.isBlank() && !seen.add(id)) duplicates.add(id);
        }
        for (Node child : node.children()) collectDuplicateExecutions(child, seen, duplicates);
    }
}
