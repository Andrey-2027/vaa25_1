package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.junit.jupiter.api.Test;

class OperationDetailsTest {

    @Test
    void selfTimeExcludesOnlyImmediateChildrenAndStillIncludesOwnJdbc() {
        Operation operation = nestedOperation();
        var details = OperationDetailsCalculator.calculate(operation);
        var root = details.root();
        var a = root.children().getFirst();
        var b = a.children().getFirst();

        assertThat(details.complete()).isTrue();
        assertThat(root.selfMs()).isEqualTo(20.0);
        assertThat(a.selfMs()).isEqualTo(20.0);
        assertThat(b.selfMs()).isEqualTo(60.0);
        assertThat(root.selfMs() + a.selfMs() + b.selfMs()).isEqualTo(100.0);
        assertThat(root.sql().count()).isEqualTo(4);
        assertThat(root.sql().totalMs()).isEqualTo(14.0);
        assertThat(root.sql().maxMs()).isEqualTo(5.0);
        assertThat(root.ownSql().count()).isEqualTo(1);
        assertThat(a.sql().count()).isEqualTo(3);
        assertThat(a.ownSql().count()).isEqualTo(1);
        assertThat(b.ownSql().count()).isEqualTo(2);
        assertThat(b.startMs()).isEqualTo(20.0);
    }

    @Test
    void v2RoundTripKeepsIdentityTimingSqlAndEntitySnapshot() throws Exception {
        Operation operation = nestedOperation();
        operation.recordContext(MdcKeys.ENTITY_DATA, "{\"name\":\"Болт\"}");
        String json = TreeJsonRenderer.render(operation, true);
        OperationDetails saved = OperationDetailsReader.read(json);

        assertThat(saved).isEqualTo(OperationDetailsCalculator.calculate(operation));
        var tree = new ObjectMapper().readTree(json);
        assertThat(tree.path("schemaVersion").asInt()).isEqualTo(2);
        assertThat(tree.path("name").asText()).isEqualTo("root");
        assertThat(tree.path("user").asText()).isEqualTo("admin");
        assertThat(tree.path("sqlCount").asInt()).isEqualTo(4);
        assertThat(tree.path("ownSqlCount").asInt()).isEqualTo(1);
        assertThat(tree.path("children").get(0).path("children").get(0)
                .path("parentSpanId").asText()).isEqualTo(tree.path("children").get(0).path("spanId").asText());
        assertThat(saved.root().children().getFirst().children().getFirst().statements())
                .hasSize(2);
    }

    @Test
    void l1JsonOmitsDetailedSqlWhileKeepingAllCounters() throws Exception {
        var json = new ObjectMapper().readTree(TreeJsonRenderer.render(nestedOperation()));
        var b = json.path("children").get(0).path("children").get(0);
        assertThat(b.has("sql")).isFalse();
        assertThat(b.path("sqlCount").asInt()).isEqualTo(2);
        assertThat(b.path("sqlTotalMs").asDouble()).isEqualTo(7.0);
    }

    @Test
    void legacyFlatChildrenRemainFlatAndUnknownMetricsStayUnknown() {
        var saved = OperationDetailsReader.read("""
                {"name":"old","durationMs":100,"sqlCount":1,"sqlTotalMs":3,
                 "children":[{"name":"A","durationMs":80,"sqlCount":1,"children":[]},
                             {"name":"B","durationMs":60,"sqlCount":2,"children":[]}]}
                """);
        assertThat(saved.schemaVersion()).isEqualTo(1);
        assertThat(saved.complete()).isFalse();
        assertThat(saved.limitations()).contains("LEGACY_TREE");
        assertThat(saved.root().children()).extracting(OperationDetails.Node::name).containsExactly("A", "B");
        assertThat(saved.root().children()).allSatisfy(node -> {
            assertThat(node.selfMs()).isNull();
            assertThat(node.startMs()).isNull();
            assertThat(node.parentSpanId()).isNull();
            assertThat(node.children()).isEmpty();
        });
        assertThat(saved.root().sql().count()).isNull();
        assertThat(saved.root().ownSql().count()).isEqualTo(1);
        assertThat(saved.operationId()).isNull();
        assertThat(saved.origin().runId()).isNull();
    }

    @Test
    void legacyConstructorsRetainArgumentsWithoutInventingCaptureMetadata() {
        var legacyRecord = new SqlRecord("select 1", 2_000_000);
        var timedRecord = new SqlRecord("select 2", 3_000_000, 5_000_000L, 8_000_000L, "query-2", false, false);
        assertThat(legacyRecord.sql()).isEqualTo("select 1");
        assertThat(legacyRecord.executionNanos()).isEqualTo(2_000_000);
        assertThat(legacyRecord.startNanos()).isNull();
        assertThat(timedRecord.endNanos()).isEqualTo(8_000_000L);
        assertThat(timedRecord.templateKey()).isNull();

        var statement = new OperationDetails.Statement(legacyRecord.sql(), 2.0);
        assertThat(statement.hasInterval()).isFalse();
        assertThat(statement.limitations()).containsExactly("SQL_INTERVAL_NOT_RECORDED");
        var stats = new OperationDetails.SqlStats(1, 2.0, 2.0);
        var root = new OperationDetails.Node("span", null, "root", 0.0, 10.0, 10.0, stats, stats,
                false, true, List.of(), List.of(statement), List.of(), null);
        var details = new OperationDetails(2, "old-operation", "old-trace", null, "admin", "session",
                null, new Origin("old-instance", "old-run", null), 0, true, List.of(), root);
        assertThat(details.operationId()).isEqualTo("old-operation");
        assertThat(details.root().statements()).containsExactly(statement);
        assertThat(details.root().context()).isEmpty();
        assertThat(details.sqlCapture()).isNull();
        assertThat(details.sqlSummary()).isNull();
    }

    @Test
    void overlappingChildrenAreNotClampedToZeroSelfTime() {
        Operation operation = nestedOperation();
        Frame overlapping = new Frame("overlap", operation.startNanos() + 20_000_000);
        overlapping.setDurationNanos(60_000_000);
        operation.addChild(overlapping);

        var details = OperationDetailsCalculator.calculate(operation);
        assertThat(details.complete()).isFalse();
        assertThat(details.root().durationMs()).isEqualTo(100.0);
        assertThat(details.root().selfMs()).isNull();
        assertThat(details.limitations()).contains("OVERLAPPING_CHILDREN", "NEGATIVE_SELF_TIME");
    }

    @Test
    void invalidJsonMissingPayloadAndUnknownVersionStayReadableButIncomplete() {
        assertThat(OperationDetailsReader.read("{").limitations()).contains("INVALID_PAYLOAD");
        assertThat(OperationDetailsReader.read(null).limitations()).contains("MISSING_PAYLOAD");
        var future = OperationDetailsReader.read("{\"schemaVersion\":99,\"name\":\"future\",\"durationMs\":10}");
        assertThat(future.root().name()).isEqualTo("future");
        assertThat(future.root().selfMs()).isNull();
        assertThat(future.limitations()).contains("UNSUPPORTED_SCHEMA_VERSION");
    }

    @Test
    void snapshotIsImmutableAndDoesNotChangeWithLaterFrameMutation() {
        Operation operation = nestedOperation();
        var snapshot = OperationDetailsCalculator.calculate(operation);
        operation.addSql(1_000_000);
        assertThat(snapshot.root().sql().count()).isEqualTo(4);
        assertThatThrownBy(() -> snapshot.root().children().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void repeatedFrameDoesNotRecursivelyCountTheSameSqlAgain() {
        Operation operation = nestedOperation();
        operation.getChildren().add(operation.getChildren().getFirst());
        var details = OperationDetailsCalculator.calculate(operation);
        assertThat(details.complete()).isFalse();
        assertThat(details.limitations()).contains("REPEATED_FRAME");
        assertThat(details.root().sql().count()).isEqualTo(4);
    }

    @Test
    void maximumDefaultDepthRoundTripsWithSqlInTheDeepestFrame() {
        Operation root = new Operation("root", "trace", "admin", null);
        root.setTraceActive(true);
        Frame parent = root;
        for (int i = 1; i < 500; i++) {
            Frame child = new Frame("frame-" + i, root.startNanos());
            child.setDurationNanos(1_000_000);
            parent.addChild(child);
            parent = child;
        }
        parent.addSql(1_000);
        parent.traceSql("select 1", root.startNanos() + 100_000, root.startNanos() + 101_000, false);
        root.setDurationNanos(1_000_000);
        var saved = OperationDetailsReader.read(TreeJsonRenderer.render(root, true));
        assertThat(saved.complete()).isTrue();
        assertThat(saved.root().sql().count()).isEqualTo(1);
        assertThat(saved.sqlCapture().partial()).isFalse();
        int count = 1;
        var node = saved.root();
        while (!node.children().isEmpty()) {
            count++;
            node = node.children().getFirst();
        }
        assertThat(count).isEqualTo(500);
        assertThat(node.statements()).singleElement().satisfies(sql -> {
            assertThat(sql.text()).isEqualTo("select 1");
            assertThat(sql.durationMs()).isEqualTo(0.001);
            assertThat(sql.hasInterval()).isTrue();
        });
    }

    @Test
    void corruptedV2IdentityAndSqlCannotBeReportedAsComplete() throws Exception {
        var json = new ObjectMapper().readTree(TreeJsonRenderer.render(nestedOperation()));
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("runId");
        ((com.fasterxml.jackson.databind.node.ObjectNode) json.path("children").get(0)).put("sqlTotalMs", -10);
        var saved = OperationDetailsReader.read(json.toString());
        assertThat(saved.complete()).isFalse();
        assertThat(saved.limitations()).contains("MISSING_OPERATION_ORIGIN", "INVALID_SQL_STATS");
    }

    static Operation nestedOperation() {
        Operation root = new Operation("root", "trace", "admin", "session",
                new Origin("installation", "run", "build"));
        Frame a = new Frame("A", root.startNanos() + 10_000_000);
        Frame b = new Frame("B", root.startNanos() + 20_000_000);
        root.addChild(a);
        a.addChild(b);
        root.addSql(3_000_000);
        a.addSql(4_000_000);
        b.addSql(5_000_000);
        b.addSql(2_000_000);
        b.traceSql("select id from example where id = ?", 5_000_000);
        b.traceSql("select id from example where id = ?", 2_000_000);
        b.setDurationNanos(60_000_000);
        a.setDurationNanos(80_000_000);
        root.setDurationNanos(100_000_000);
        return root;
    }
}
