package org.ipro.telemetry.api;

import java.util.List;

import org.ipro.telemetry.api.OperationDetails.Node;
import org.ipro.telemetry.api.OperationDetails.SqlStats;
import org.ipro.telemetry.api.OperationDetails.Statement;
import org.ipro.telemetry.api.OperationTimeline.Range;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OperationTimelineTest {

    @Test void calculatesGapsFromImmediateChildrenAndSubtractsSqlOnlyAtItsOwner() {
        var b = node("b", "a", 20, 60, 60, 1, List.of(sql("b-sql", 35, 40)), List.of(), List.of());
        var a = node("a", "root", 10, 80, 20, 1, List.of(sql("a-sql", 81, 84)), List.of(b), List.of());
        var root = node("root", null, 0, 100, 20, 1, List.of(sql("root-sql", 2, 4)), List.of(a), List.of());
        var timeline = OperationTimeline.from(details(root));
        var rootTiming = timeline.root();
        var aTiming = rootTiming.children().getFirst();
        var bTiming = aTiming.children().getFirst();

        assertThat(timeline.services().durationMs()).isEqualTo(100);
        assertThat(rootTiming.serviceGaps()).containsExactly(new Range(0, 10), new Range(90, 100));
        assertThat(aTiming.serviceGaps()).containsExactly(new Range(10, 20), new Range(80, 90));
        assertThat(bTiming.serviceGaps()).containsExactly(new Range(20, 80));
        assertThat(rootTiming.uncovered()).containsExactly(new Range(0, 2), new Range(4, 10), new Range(90, 100));
        assertThat(aTiming.uncovered()).containsExactly(new Range(10, 20), new Range(80, 81), new Range(84, 90));
        assertThat(bTiming.uncovered()).containsExactly(new Range(20, 35), new Range(40, 80));
        assertThat(rootTiming.positionedSql()).extracting(Statement::executionId).containsExactly("root-sql");
        assertThat(aTiming.positionedSql()).extracting(Statement::executionId).containsExactly("a-sql");
        assertThat(bTiming.positionedSql()).extracting(Statement::executionId).containsExactly("b-sql");
        assertThat(List.of(rootTiming, aTiming, bTiming)).allSatisfy(timing -> {
            assertThat(timing.available()).isTrue();
            assertThat(timing.limitations()).isEmpty();
        });
        assertThat(List.of(root, a, b)).extracting(Node::durationMs).containsExactly(100.0, 80.0, 60.0);
        assertThat(List.of(root, a, b)).extracting(Node::selfMs).containsExactly(20.0, 20.0, 60.0);
        assertThat(root.ownSql().count()).isEqualTo(1);
        assertThat(root.sql().count()).isEqualTo(3);
    }

    @Test void missingPositionsKeepTheBreakdownPartialAndUnknownTextKeepsThePosition() {
        var missing = new Statement("old query", 5.0);
        var noText = new Statement(null, 10.0, 20.0, 30.0, "no-text", false, false, List.of());
        var root = node("root", null, 0, 100, 100, 3, List.of(missing, noText), List.of(), List.of());
        var timeline = OperationTimeline.from(details(root));

        assertThat(timeline.services().complete()).isTrue();
        assertThat(timeline.root().available()).isTrue();
        assertThat(timeline.root().limitations()).containsExactly("SQL_INTERVAL_NOT_RECORDED", "SQL_INTERVALS_INCOMPLETE");
        assertThat(timeline.root().positionedSql()).extracting(Statement::executionId).containsExactly("no-text");
        assertThat(timeline.root().uncovered()).containsExactly(new Range(0, 20), new Range(30, 100));
    }

    @Test void groupsTheSameTemplatePerOwnerAndSeparatesSqlTimeFromTheRange() {
        String key = SqlTemplateKey.from("select id from t where id=?");
        var child = node("child", "root", 80, 50, 50, 1,
                List.of(keyedSql("child-execution", 85, 90, key)), List.of(), List.of());
        var root = node("root", null, 0, 200, 150, 3,
                List.of(keyedSql("last", 150, 176, key), keyedSql("first", 10, 13, key),
                        keyedSql("middle", 40, 44, key)), List.of(child), List.of());
        var breakdown = OperationTimeline.from(details(root)).root();

        assertThat(breakdown.sql().groups()).hasSize(1);
        var group = breakdown.sql().groups().getFirst();
        assertThat(group.templateKey()).isEqualTo(key);
        assertThat(group.count()).isEqualTo(3);
        assertThat(group.sumMs()).isEqualTo(33);
        assertThat(group.maxMs()).isEqualTo(26);
        assertThat(group.range()).isEqualTo(new Range(10, 176));
        assertThat(group.rangeMs()).isEqualTo(166);
        assertThat(group.segments()).extracting(sql -> new Range(sql.startMs(), sql.endMs()))
                .containsExactly(new Range(10, 13), new Range(40, 44), new Range(150, 176));
        assertThat(group.executions()).extracting(Statement::executionId).containsExactly("first", "middle", "last");
        assertThat(group.partial()).isFalse();
        var childGroup = breakdown.children().getFirst().sql().groups().getFirst();
        assertThat(childGroup.templateKey()).isEqualTo(key);
        assertThat(childGroup.executions()).extracting(Statement::executionId).containsExactly("child-execution");
        assertThat(root.sql().count()).isEqualTo(4);
    }

    @Test void truncatedTextUsesOnlyItsSavedKeyAndUnknownStatementsRemainSeparate() {
        String prefix = "select id from t where ";
        String firstKey = SqlTemplateKey.from(prefix + "a=?");
        String secondKey = SqlTemplateKey.from(prefix + "b=?");
        var first = new Statement(prefix, 2.0, 2.0, 4.0, "first", false, true, List.of(), firstKey);
        var second = new Statement(prefix, 2.0, 5.0, 7.0, "second", false, true, List.of(), secondKey);
        var oldFirst = new Statement(prefix, 2.0, 8.0, 10.0, "old-first", false, true, List.of());
        var oldSecond = new Statement(prefix, 2.0, 11.0, 13.0, "old-second", false, true, List.of());
        var noText = new Statement(null, 1.0, 14.0, 15.0, "unknown-text", false, false, List.of());
        var root = node("root", null, 0, 20, 20, 5, List.of(second, oldSecond, first, oldFirst, noText),
                List.of(), List.of());
        var breakdown = OperationTimeline.from(details(root)).root();

        assertThat(breakdown.sql().groups()).extracting(OperationTimeline.SqlGroup::templateKey)
                .containsExactly(firstKey, secondKey);
        assertThat(breakdown.sql().groups()).allSatisfy(group -> {
            assertThat(group.count()).isEqualTo(1);
            assertThat(group.partial()).isTrue();
        });
        assertThat(breakdown.sql().ungroupedExecutions()).extracting(Statement::executionId)
                .containsExactly("old-first", "old-second", "unknown-text");
        assertThat(breakdown.sql().ungroupedExecutions().getLast().limitations()).contains("SQL_TEXT_NOT_RECORDED");
        assertThat(breakdown.positionedSql()).hasSize(5);
    }

    @Test void partialGroupSeparatesSavedDurationsFromTheRangeOfVerifiedSegments() {
        String key = SqlTemplateKey.from("select 1");
        var offScale = new Statement("select 1", 2.0, null, null, "off-scale", false, false, List.of(), key);
        var root = node("root", null, 0, 20, 20, 5,
                List.of(offScale, keyedSql("visible", 10, 13, key)), List.of(), List.of());
        var group = OperationTimeline.from(details(root)).root().sql().groups().getFirst();
        assertThat(group.partial()).isTrue();
        assertThat(group.executions()).extracting(Statement::executionId).containsExactly("visible", "off-scale");
        assertThat(group.count()).isEqualTo(2);
        assertThat(group.sumMs()).isEqualTo(5);
        assertThat(group.maxMs()).isEqualTo(3);
        assertThat(group.rangeMs()).isEqualTo(3);
        assertThat(group.segments()).extracting(Statement::executionId).containsExactly("visible");
    }

    @Test void knownGroupPreservesNumericExecutionsWhenItsOwnerHasNoReliableBreakdown() {
        String key = SqlTemplateKey.from("select 1");
        var root = node("root", null, 0, 20, 20, 2,
                List.of(keyedSql("within", 2, 5, key), keyedSql("outside", 19, 23, key)), List.of(), List.of());
        var breakdown = OperationTimeline.from(details(root)).root();
        var group = breakdown.sql().groups().getFirst();

        assertThat(breakdown.available()).isFalse();
        assertThat(breakdown.limitations()).contains("SQL_OUTSIDE_OWNER");
        assertThat(group.partial()).isTrue();
        assertThat(group.count()).isEqualTo(2);
        assertThat(group.sumMs()).isEqualTo(7);
        assertThat(group.maxMs()).isEqualTo(4);
        assertThat(group.segments()).isEmpty();
        assertThat(group.rangeMs()).isNull();
        assertThat(breakdown.sql().coverage()).isEqualTo(new OperationTimeline.SqlCoverage(2, 2, 1, 0, 2, 0, 0, false));
    }

    @Test void reportsMeasuredAndRetainedCoverageSeparatelyForAnOperationAndItsNodes() {
        var child = node("child", "root", 40, 20, 20, 2,
                List.of(new Statement("truncated", 1.0, 42.0, 43.0, "child-sql", false, true, List.of())),
                List.of(), List.of());
        var root = node("root", null, 0, 100, 80, 2,
                List.of(new Statement(null, 3.0, 2.0, 5.0, "root-sql", false, false, List.of())),
                List.of(child), List.of());
        var details = new OperationDetails(2, "operation", "trace", null, null, null, null, null, 0, true,
                List.of(), root, new OperationDetails.SqlCapture(2, 2, 1, 2, 1, true, 8192));
        var timeline = OperationTimeline.from(details);

        assertThat(timeline.coverage()).isEqualTo(new OperationTimeline.SqlCoverage(4, 2, 2, 2, 1, 2, 1, true));
        assertThat(timeline.root().sql().coverage()).isEqualTo(new OperationTimeline.SqlCoverage(2, 1, 1, 1, 0, 1, 0, false));
        assertThat(timeline.root().children().getFirst().sql().coverage())
                .isEqualTo(new OperationTimeline.SqlCoverage(2, 1, 1, 1, 1, 1, 1, false));
        assertThat(timeline.coverage().partial()).isTrue();

        var withoutTrace = OperationTimeline.from(details(node("root", null, 0, 100, 100, 5,
                List.of(), List.of(), List.of())));
        assertThat(withoutTrace.coverage()).isEqualTo(new OperationTimeline.SqlCoverage(5, 0, 0, 0, 0, 5, 0, false));
    }

    @Test void groupKeepsSimultaneousZeroLengthExecutionsAndReportsUnknownDuration() {
        String key = SqlTemplateKey.from("select 1");
        var unknown = new Statement("select 1", null, null, null, "unknown", false, false, List.of(), key);
        var root = node("root", null, 0, 20, 20, 3,
                List.of(unknown, keyedSql("first", 5, 5, key), keyedSql("second", 5, 5, key)), List.of(), List.of());
        var group = OperationTimeline.from(details(root)).root().sql().groups().getFirst();
        assertThat(group.partial()).isTrue();
        assertThat(group.count()).isEqualTo(3);
        assertThat(group.sumMs()).isNull();
        assertThat(group.maxMs()).isNull();
        assertThat(group.rangeMs()).isZero();
        assertThat(group.segments()).extracting(Statement::executionId).containsExactly("first", "second");
    }

    @Test void invalidServiceBoundsPreventOnlyTheAffectedBreakdown() {
        var good = node("good", "root", 10, 10, 10, 0, List.of(), List.of(), List.of());
        var outside = node("outside", "root", 90, 20, 20, 0, List.of(), List.of(), List.of());
        var negative = node("negative", "root", 5, -1, 0, 0, List.of(), List.of(), List.of());
        var root = node("root", null, 0, 100, 70, 0, List.of(), List.of(outside, good, negative), List.of());
        var timeline = OperationTimeline.from(details(root));

        assertThat(timeline.services().available()).isTrue();
        assertThat(timeline.root().available()).isFalse();
        assertThat(timeline.root().serviceGaps()).isEmpty();
        assertThat(timeline.root().uncovered()).isEmpty();
        assertThat(timeline.root().limitations()).contains("TIMELINE_OUTSIDE_PARENT", "TIMELINE_INVALID_INTERVAL");
        assertThat(timeline.root().children()).extracting(OperationTimeline.Breakdown::available)
                .containsExactly(false, true, false);
        assertThat(timeline.root().children().get(1).uncovered()).containsExactly(new Range(10, 20));
    }

    @Test void overlappingChildrenAndUnclosedCallsDoNotProduceASplit() {
        var first = node("first", "root", 10, 30, 30, 0, List.of(), List.of(), List.of());
        var overlapping = node("second", "root", 25, 20, 20, 0, List.of(), List.of(), List.of());
        var root = node("root", null, 0, 100, 50, 0, List.of(), List.of(first, overlapping), List.of());
        var breakdown = OperationTimeline.from(details(root)).root();
        assertThat(breakdown.available()).isFalse();
        assertThat(breakdown.serviceGaps()).isEmpty();
        assertThat(breakdown.limitations()).contains("TIMELINE_OVERLAP");

        var unclosed = node("root", null, 0, 100, 50, 0, List.of(), List.of(first), List.of("UNCLOSED_FRAME"));
        var timeline = OperationTimeline.from(details(unclosed));
        assertThat(timeline.services().available()).isFalse();
        assertThat(timeline.root().limitations()).contains("TIMELINE_UNCLOSED");
        assertThat(timeline.root().children().getFirst().available()).isFalse();
    }

    @Test void discardedChildrenPreventUncoveredTimeFromBeingInferredAtThatNode() {
        var damaged = node("damaged", "root", 10, 20, 20, 0, List.of(), List.of(), List.of("INVALID_NODE"));
        var intact = node("intact", "root", 50, 20, 20, 0, List.of(), List.of(), List.of());
        var root = node("root", null, 0, 100, 60, 0, List.of(), List.of(damaged, intact), List.of("INVALID_NODE"));
        var breakdown = OperationTimeline.from(details(root)).root();

        assertThat(breakdown.available()).isFalse();
        assertThat(breakdown.limitations()).contains("INVALID_NODE");
        assertThat(breakdown.children().getFirst().uncovered()).isEmpty();
        assertThat(breakdown.children().getLast().uncovered()).containsExactly(new Range(50, 70));
    }

    @Test void contradictorySqlKeepsServiceGapsButPreventsAnUncoveredTimeBreakdown() {
        var child = node("child", "root", 40, 20, 20, 0, List.of(), List.of(), List.of());
        var backwards = new Statement("query", 1.0, 90.0, 89.0, "backwards", false, false, List.of());
        var root = node("root", null, 0, 100, 80, 5,
                List.of(sql("crosses-child", 35, 45), sql("outside", 95, 105), backwards,
                        sql("first", 10, 20), sql("overlapping", 15, 25)), List.of(child), List.of());
        var timeline = OperationTimeline.from(details(root));

        assertThat(timeline.services().complete()).isTrue();
        assertThat(timeline.root().available()).isFalse();
        assertThat(timeline.root().limitations()).contains("SQL_OVERLAPS_CHILD", "SQL_OUTSIDE_OWNER",
                "INVALID_SQL_INTERVAL", "SQL_INTERVAL_OVERLAP");
        assertThat(timeline.root().serviceGaps()).containsExactly(new Range(0, 40), new Range(60, 100));
        assertThat(timeline.root().positionedSql()).isEmpty();
        assertThat(timeline.root().uncovered()).isEmpty();
        assertThat(timeline.root().children().getFirst().available()).isTrue();
    }

    @Test void duplicateExecutionIdsDoNotYieldAPlacementInEitherOwner() {
        String key = SqlTemplateKey.from("select 1");
        var child = node("child", "root", 40, 20, 20, 1, List.of(keyedSql("same", 42, 43, key)), List.of(), List.of());
        var root = node("root", null, 0, 100, 80, 1, List.of(keyedSql("same", 1, 2, key)), List.of(child), List.of());
        var breakdown = OperationTimeline.from(details(root)).root();

        assertThat(List.of(breakdown, breakdown.children().getFirst())).allSatisfy(timing -> {
            assertThat(timing.available()).isFalse();
            assertThat(timing.limitations()).containsExactly("DUPLICATE_SQL_EXECUTION");
            assertThat(timing.positionedSql()).isEmpty();
            assertThat(timing.sql().groups()).isEmpty();
            assertThat(timing.sql().ungroupedExecutions()).hasSize(1);
        });
    }

    @Test void abuttingMeasurementsLeaveNoPhantomGapAndAnInstantDoesNotConsumeTime() {
        var child = node("child", "root", 0.1, 0.2, 0.2, 0, List.of(), List.of(), List.of());
        var root = node("root", null, 0, 0.4, 0.2, 3,
                List.of(sql("after", 0.3, 0.4), sql("marker", 0.3, 0.3), sql("before", 0, 0.1)),
                List.of(child), List.of());
        var timeline = OperationTimeline.from(details(root));
        assertThat(timeline.root().available()).isTrue();
        assertThat(timeline.root().limitations()).isEmpty();
        assertThat(timeline.root().uncovered()).isEmpty();
        assertThat(timeline.root().positionedSql()).extracting(Statement::executionId)
                .containsExactly("before", "after", "marker");

        var zero = node("root", null, 0, 0, 0, 1, List.of(sql("instant", 0, 0)), List.of(), List.of());
        var zeroTiming = OperationTimeline.from(details(zero)).root();
        assertThat(zeroTiming.available()).isTrue();
        assertThat(zeroTiming.serviceGaps()).isEmpty();
        assertThat(zeroTiming.uncovered()).isEmpty();
        assertThat(zeroTiming.positionedSql()).hasSize(1);
    }

    @Test void legacyAndFuturePayloadDoNotAcquireNewPositions() {
        for (var version : List.of(1, 99)) {
            var saved = OperationDetailsReader.read("""
                    {"schemaVersion":%d,"name":"root","durationMs":100,"sql":[{"text":"select 1","ms":2}]}
                    """.formatted(version));
            var timeline = OperationTimeline.from(saved);
            assertThat(timeline.root().available()).isFalse();
            assertThat(timeline.root().limitations()).contains("TIMELINE_UNAVAILABLE");
            assertThat(timeline.root().positionedSql()).isEmpty();
            assertThat(timeline.root().sql().groups()).isEmpty();
            assertThat(timeline.root().sql().ungroupedExecutions()).containsExactly(saved.root().statements().getFirst());
            assertThat(saved.root().statements().getFirst().durationMs()).isEqualTo(2);
        }
    }

    private static Statement sql(String id, double start, double end) {
        return new Statement("select 1", end - start, start, end, id, false, false, List.of());
    }

    private static Statement keyedSql(String id, double start, double end, String key) {
        return new Statement("select 1", end - start, start, end, id, false, false, List.of(), key);
    }

    private static Node node(String id, String parent, double start, double duration, double self, int ownCount,
                             List<Statement> statements, List<Node> children, List<String> limitations) {
        int totalCount = ownCount + children.stream().mapToInt(child -> child.sql().count()).sum();
        return new Node(id, parent, id, start, duration, self, new SqlStats(ownCount, null, null),
                new SqlStats(totalCount, null, null), false, limitations.isEmpty(), limitations, statements, children, null);
    }

    private static OperationDetails details(Node root) {
        return new OperationDetails(2, "operation", "trace", null, null, null, null, null,
                0, root.complete(), root.limitations(), root);
    }
}
