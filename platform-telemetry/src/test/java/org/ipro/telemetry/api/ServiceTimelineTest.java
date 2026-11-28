package org.ipro.telemetry.api;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ServiceTimelineTest {
    private static final OperationDetails.SqlStats SQL = new OperationDetails.SqlStats(0, 0.0, 0.0);

    @Test void sharedOriginKeepsNested1008060AndExistingMetricsUnchanged() {
        var b = node("b", "a", 20, 60, List.of(), List.of());
        var a = node("a", "root", 10, 80, List.of(b), List.of());
        var root = node("root", null, 0, 100, List.of(a), List.of());
        var details = details(root);
        var timeline = ServiceTimeline.from(details);
        assertThat(timeline.available()).isTrue(); assertThat(timeline.complete()).isTrue();
        assertThat(timeline.durationMs()).isEqualTo(100);
        assertThat(timeline.root().startMs()).isEqualTo(0);
        assertThat(timeline.root().endMs()).isEqualTo(100);
        assertThat(timeline.root().children().getFirst().startMs()).isEqualTo(10);
        assertThat(timeline.root().children().getFirst().endMs()).isEqualTo(90);
        assertThat(timeline.root().children().getFirst().children().getFirst().startMs()).isEqualTo(20);
        assertThat(timeline.root().children().getFirst().children().getFirst().endMs()).isEqualTo(80);
        assertThat(details.root()).isSameAs(root);
        assertThat(root.durationMs()).isEqualTo(100);
        assertThat(a.durationMs()).isEqualTo(80); assertThat(b.durationMs()).isEqualTo(60);
        assertThat(root.sql()).isSameAs(SQL);
        assertThatThrownBy(() -> timeline.root().children().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void legacyAndFuturePayloadNeverAcquireInventedPositions() {
        for (String json : List.of("{\"name\":\"old\",\"durationMs\":100,\"children\":[{\"name\":\"A\",\"durationMs\":80}]}",
                "{\"schemaVersion\":99,\"name\":\"future\",\"startMs\":0,\"durationMs\":100}")) {
            var timeline = ServiceTimeline.from(OperationDetailsReader.read(json));
            assertThat(timeline.available()).isFalse(); assertThat(timeline.durationMs()).isNull();
            assertThat(timeline.root().drawable()).isFalse(); assertThat(timeline.root().startMs()).isNull();
            assertThat(timeline.limitations()).containsExactly("TIMELINE_UNAVAILABLE");
        }
    }

    @Test void badChildDoesNotEraseValidRootOrOtherChildrenAndIsNotClipped() {
        var bad = node("bad", "root", 90, 20, List.of(), List.of());
        var good = node("good", "root", 10, 20, List.of(), List.of());
        var timeline = ServiceTimeline.from(details(node("root", null, 0, 100, List.of(bad, good), List.of())));
        assertThat(timeline.available()).isTrue(); assertThat(timeline.complete()).isFalse();
        assertThat(timeline.root().children().getFirst().drawable()).isFalse();
        assertThat(timeline.root().children().getFirst().endMs()).isEqualTo(110);
        assertThat(timeline.root().children().get(1).drawable()).isTrue();
        assertThat(timeline.limitations()).contains("TIMELINE_OUTSIDE_PARENT");
    }

    @Test void overlapIsReportedWithoutChangingEitherSavedInterval() {
        var timeline = ServiceTimeline.from(details(node("root", null, 0, 100,
                List.of(node("a", "root", 10, 60, List.of(), List.of()),
                        node("b", "root", 60, 20, List.of(), List.of())), List.of())));
        assertThat(timeline.available()).isTrue(); assertThat(timeline.complete()).isFalse();
        assertThat(timeline.limitations()).contains("TIMELINE_OVERLAP");
        assertThat(timeline.root().children()).allSatisfy(child -> assertThat(child.drawable()).isTrue());
        assertThat(timeline.root().children().getFirst().endMs()).isEqualTo(70);
        assertThat(timeline.root().children().get(1).startMs()).isEqualTo(60);
    }

    @Test void touchingServiceBoundsAllowMillisecondConversionRounding() {
        var nested = node("nested", "second", 0.8, 0.1, List.of(), List.of());
        var first = node("first", "root", 0.1, 0.2, List.of(), List.of());
        var second = node("second", "root", 0.3, 0.6, List.of(nested), List.of());
        var timeline = ServiceTimeline.from(details(node("root", null, 0, 1, List.of(first, second), List.of())));

        assertThat(timeline.complete()).isTrue();
        assertThat(timeline.limitations()).isEmpty();
        assertThat(timeline.root().children().get(1).children().getFirst().drawable()).isTrue();

        var overlapping = node("second", "root", 0.299999, 0.6, List.of(), List.of());
        var withOverlap = ServiceTimeline.from(details(node("root", null, 0, 1, List.of(first, overlapping), List.of())));
        assertThat(withOverlap.limitations()).contains("TIMELINE_OVERLAP");
    }

    @Test void unreadableChildrenLeaveAvailableButPartialServiceTimeline() {
        for (String children : List.of("[null]", "{}")) {
            var saved = OperationDetailsReader.read("""
                    {"schemaVersion":2,"name":"root","spanId":"root","startMs":0,"durationMs":100,"selfMs":100,
                     "ownSqlCount":0,"ownSqlTotalMs":0,"ownSqlMaxMs":0,"sqlCount":0,"sqlTotalMs":0,"sqlMaxMs":0,
                     "complete":true,"children":%s}
                    """.formatted(children));
            var timeline = ServiceTimeline.from(saved);

            assertThat(timeline.available()).isTrue();
            assertThat(timeline.complete()).isFalse();
            assertThat(timeline.limitations()).contains(children.equals("[null]") ? "INVALID_NODE" : "INVALID_CHILDREN");
            assertThat(timeline.root().endMs()).isEqualTo(100);
        }
    }

    @Test void zeroDurationIsValidAndNonFiniteOrNegativeValuesAreUnavailable() {
        assertThat(ServiceTimeline.from(details(node("root", null, 0, 0, List.of(), List.of()))).available()).isTrue();
        for (double duration : new double[] { -1, Double.NaN, Double.POSITIVE_INFINITY }) {
            assertThat(ServiceTimeline.from(details(node("root", null, 0, duration, List.of(), List.of()))).available()).isFalse();
        }
        assertThat(ServiceTimeline.from(details(node("root", null, 1, 10, List.of(), List.of()))).available()).isFalse();
    }

    @Test void brokenIdentityAndItsDescendantsDoNotGetTrustedBars() {
        var child = node("a", "wrong", 10, 50,
                List.of(node("b", "a", 20, 20, List.of(), List.of())), List.of());
        var timeline = ServiceTimeline.from(details(node("root", null, 0, 100, List.of(child), List.of())));
        assertThat(timeline.available()).isTrue(); assertThat(timeline.complete()).isFalse();
        assertThat(timeline.root().children().getFirst().drawable()).isFalse();
        assertThat(timeline.root().children().getFirst().limitations()).contains("TIMELINE_INVALID_IDENTITY");
        assertThat(timeline.root().children().getFirst().children().getFirst().drawable()).isFalse();
    }

    @Test void missingSqlOrOriginDoesNotDisableKnownServicePositionsButDroppedFramesLimitCompleteness() {
        var root = node("root", null, 0, 100, List.of(), List.of("INCOMPLETE_DATA", "MISSING_OPERATION_ORIGIN"));
        var timeline = ServiceTimeline.from(details(root));
        assertThat(timeline.available()).isTrue(); assertThat(timeline.complete()).isTrue();
        var limited = ServiceTimeline.from(details(node("root", null, 0, 100, List.of(), List.of("FRAME_LIMIT"))));
        assertThat(limited.available()).isTrue(); assertThat(limited.complete()).isFalse();
        assertThat(limited.limitations()).contains("FRAME_LIMIT");
    }

    @Test void unclosedSavedFramesAreNotRenderedAsCompletedCalls() {
        var timeline = ServiceTimeline.from(details(node("root", null, 0, 100, List.of(), List.of("UNCLOSED_FRAME"))));
        assertThat(timeline.available()).isFalse();
        assertThat(timeline.limitations()).contains("TIMELINE_UNCLOSED");
    }

    private static OperationDetails.Node node(String id, String parent, double start, double duration,
                                               List<OperationDetails.Node> children, List<String> limitations) {
        return new OperationDetails.Node(id, parent, id, start, duration, null, SQL, SQL,
                false, limitations.isEmpty(), limitations, List.of(), children, null);
    }
    private static OperationDetails details(OperationDetails.Node root) {
        return new OperationDetails(2, "operation", "trace", null, null, null, null,
                new OperationDetails.Origin(null, null, null), 0, false, List.of(), root);
    }
}
