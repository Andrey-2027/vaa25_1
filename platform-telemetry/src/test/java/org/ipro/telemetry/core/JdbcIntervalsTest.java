package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ServiceLoader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.hibernate.event.monitor.spi.EventMonitor;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.ServiceTimeline;
import org.ipro.telemetry.api.TraceLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class JdbcIntervalsTest {
    private final SqlStatementListener listener = new SqlStatementListener();
    private final SqlExecutionMonitor monitor = new SqlExecutionMonitor(null);

    @AfterEach void clean() {
        listener.end(); SqlTimingBridge.setOperationContext(null); SqlTimingBridge.clearThreadState();
        TelemetryGuard.setEnabled(true); MDC.clear();
    }

    private OperationContext context(TraceLimits limits) {
        var context = new OperationContext(new PerfCounterStore(60), () -> "admin", op -> {}, 500,
                new Origin("test", "run", "15-2"), limits);
        SqlTimingBridge.setOperationContext(context); return context;
    }
    private Operation start(OperationContext context, boolean trace) {
        MDC.put(MdcKeys.TRACE, trace ? "1" : "0"); return (Operation) context.beginFrame("root");
    }
    private void finish(OperationContext context, Frame frame) {
        context.endFrame(frame, System.nanoTime() - frame.startNanos(), null);
    }
    private void execute(String sql, boolean batch) {
        var event = batch ? monitor.beginJdbcBatchExecutionEvent() : monitor.beginJdbcPreparedStatementExecutionEvent();
        if (batch) listener.jdbcExecuteBatchStart(); else listener.jdbcExecuteStatementStart();
        if (batch) monitor.completeJdbcBatchExecutionEvent(event, sql);
        else monitor.completeJdbcPreparedStatementExecutionEvent(event, sql);
        if (batch) listener.jdbcExecuteBatchEnd(); else listener.jdbcExecuteStatementEnd();
    }

    @Test void providerIsRegisteredThroughHibernateSpi() {
        assertThat(ServiceLoader.load(EventMonitor.class).stream().map(ServiceLoader.Provider::type))
                .contains(SqlExecutionMonitor.class);
    }

    @Test void repeatExecutionUsesActualSqlAndDoesNotConsumePreparedText() {
        var context = context(TraceLimits.DEFAULT); var root = start(context, true);
        new SqlStatementInspector().inspect("prepared but not executed");
        execute("select actual", false); execute("select actual", false); execute("insert actual", true);
        finish(context, root);
        var details = OperationDetailsReader.read(TreeJsonRenderer.render(root, true));
        assertThat(details.root().statements()).extracting(OperationDetails.Statement::text)
                .containsExactly("select actual", "select actual", "insert actual");
        assertThat(details.root().statements()).allSatisfy(sql -> assertThat(sql.hasInterval()).isTrue());
        assertThat(details.root().statements()).extracting(OperationDetails.Statement::executionId).doesNotHaveDuplicates();
        var keys = details.root().statements().stream().map(OperationDetails.Statement::templateKey).toList();
        assertThat(keys).doesNotContainNull();
        assertThat(keys.get(0)).isEqualTo(keys.get(1)).isNotEqualTo(keys.get(2));
        assertThat(details.root().statements().getLast().batch()).isTrue();
        assertThat(details.root().ownSql().count()).isEqualTo(3);
        assertThat(details.sqlCapture().partial()).isFalse();
    }

    @Test void ownerIsCapturedAtStartAndEndDoesNotChargeCurrentChild() {
        var context = context(TraceLimits.DEFAULT); var root = start(context, true);
        var event = monitor.beginJdbcPreparedStatementExecutionEvent(); listener.jdbcExecuteStatementStart();
        var child = context.beginFrame("child");
        monitor.completeJdbcPreparedStatementExecutionEvent(event, "select owner"); listener.jdbcExecuteStatementEnd();
        finish(context, child); finish(context, root);
        assertThat(root.getSqlCount()).isEqualTo(1); assertThat(child.getSqlCount()).isZero();
        assertThat(OperationDetailsCalculator.calculate(root).root().statements().getFirst().hasInterval()).isTrue();
    }

    @Test void fallbackKeepsUnknownTextAndNeverBorrowsLastPrepare() {
        var context = context(TraceLimits.DEFAULT); var root = start(context, true);
        SqlTimingBridge.setLastStatement("stale prepare");
        listener.jdbcExecuteStatementStart(); listener.jdbcExecuteStatementEnd(); finish(context, root);
        var sql = OperationDetailsCalculator.calculate(root).root().statements().getFirst();
        assertThat(sql.hasInterval()).isTrue(); assertThat(sql.text()).isNull();
        assertThat(sql.templateKey()).isNull();
        assertThat(sql.limitations()).contains("SQL_TEXT_NOT_RECORDED");
        assertThat(SqlTimingBridge.takeLastStatement()).isNull();
    }

    @Test void disabledAndLoggingInnerCallbacksDoNotConsumeOuterStart() {
        var context = context(TraceLimits.DEFAULT); var root = start(context, true);
        var event = monitor.beginJdbcPreparedStatementExecutionEvent(); listener.jdbcExecuteStatementStart();
        TelemetryGuard.insideLogging(() -> execute("telemetry insert", false));
        TelemetryGuard.setEnabled(false); execute("disabled", false); TelemetryGuard.setEnabled(true);
        listener.jdbcExecuteStatementEnd(); monitor.completeJdbcPreparedStatementExecutionEvent(event, "outer");
        finish(context, root);
        assertThat(root.getSqlCount()).isEqualTo(1);
        assertThat(root.getTraceSqls()).extracting(SqlRecord::sql).containsExactly("outer");
    }

    @Test void noTraceRetainsOnlyCountersAndNextOperationDoesNotInheritPendingToken() {
        var context = context(TraceLimits.DEFAULT); var root = start(context, false);
        for (int i = 0; i < 2_100; i++) execute("select not retained", false);
        finish(context, root);
        assertThat(root.getSqlCount()).isEqualTo(2_100); assertThat(root.getTraceSqls()).isEmpty();
        var abandoned = start(context, true); monitor.beginJdbcPreparedStatementExecutionEvent(); finish(context, abandoned);
        var next = start(context, true); listener.jdbcExecuteStatementStart(); listener.jdbcExecuteStatementEnd(); finish(context, next);
        assertThat(next.getTraceSqls()).hasSize(1); assertThat(next.getTraceSqls().getFirst().sql()).isNull();
    }

    @Test void globalCountLimitPreservesCountersAndServiceMetrics() {
        var context = context(new TraceLimits(2, 4000, 1_048_576)); var root = start(context, true);
        execute("root", false);
        var child = context.beginFrame("child"); execute("child", false); execute("dropped child", false);
        finish(context, child); execute("dropped root", false); finish(context, root);
        var details = OperationDetailsReader.read(TreeJsonRenderer.render(root, true));
        assertThat(details.root().sql().count()).isEqualTo(4);
        assertThat(details.sqlCapture().capturedExecutions()).isEqualTo(2);
        assertThat(details.sqlCapture().droppedExecutions()).isEqualTo(2);
        assertThat(details.complete()).isTrue(); assertThat(ServiceTimeline.from(details).complete()).isTrue();
        assertThat(details.sqlCapture().partial()).isTrue();
    }

    @Test void textBudgetPreservesUtf16AndJsonByteBudgetAndCounts() throws Exception {
        var context = context(new TraceLimits(2000, 9, 8192)); var root = start(context, true);
        for (int i = 0; i < 50; i++) execute("12345678😀\"\n".repeat(1000), false);
        finish(context, root);
        String payload = TreeJsonRenderer.render(root, true);
        assertThat(payload.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(8192);
        assertThat(new ObjectMapper().readTree(payload).path("schemaVersion").asInt()).isEqualTo(2);
        var details = OperationDetailsReader.read(payload);
        assertThat(details.root().sql().count()).isEqualTo(50);
        assertThat(details.sqlCapture().capturedExecutions() + details.sqlCapture().droppedExecutions()).isEqualTo(50);
        assertThat(details.root().statements()).allSatisfy(sql -> {
            assertThat(sql.text()).isEqualTo("12345678"); assertThat(sql.textTruncated()).isTrue();
        });
        assertThat(details.sqlCapture().partial()).isTrue();
    }

    @Test void payloadLimitStillProducesReadableJsonWithRootCounters() throws Exception {
        var context = context(new TraceLimits(2000, 4000, 4096)); var root = start(context, true);
        root.recordContext(MdcKeys.ENTITY_DATA, "{\"blob\":\"" + "x".repeat(1_000_000) + "\"}");
        for (int i = 0; i < 80; i++) { var child = context.beginFrame("child" + i); execute("select", false); finish(context, child); }
        finish(context, root);
        String payload = TreeJsonRenderer.render(root, true);
        assertThat(payload.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4096);
        assertThat(new ObjectMapper().readTree(payload).path("payloadTruncated").asBoolean()).isTrue();
        var details = OperationDetailsReader.read(payload);
        assertThat(details.root().sql().count()).isEqualTo(80);
        assertThat(details.sqlCapture().droppedExecutions()).isEqualTo(80);
        assertThat(details.limitations()).contains("PAYLOAD_LIMIT");
    }

    @Test void storesKeysFromFullTextEvenAfterTruncationAndBudgetAdoption() throws Exception {
        var context = context(new TraceLimits(20, 45, 1_048_576));
        var root = start(context, true);
        String prefix = "select id from example where " + "id > 0 and ".repeat(500);
        String first = prefix + "\"Status A\" = 1";
        String second = prefix + "\"Status B\" = 1";
        execute(first, false);
        execute(first, false);
        execute(second, false);

        var detached = new Frame("detached", System.nanoTime());
        detached.traceSql(first, 1_000);
        detached.setDurationNanos(0);
        assertThat(detached.getTraceSqls().getFirst().textTruncated()).isTrue();
        root.addChild(detached);
        finish(context, root);

        String payload = TreeJsonRenderer.render(root, true);
        var json = new ObjectMapper().readTree(payload);
        assertThat(json.path("schemaVersion").asInt()).isEqualTo(2);
        var saved = OperationDetailsReader.read(payload);
        var statements = saved.root().statements();
        assertThat(statements).extracting(OperationDetails.Statement::text).containsOnly(prefix.substring(0, 45));
        assertThat(statements).allSatisfy(sql -> assertThat(sql.textTruncated()).isTrue());
        var keys = statements.stream().map(OperationDetails.Statement::templateKey).toList();
        assertThat(keys).doesNotContainNull();
        assertThat(keys.get(0)).isEqualTo(keys.get(1)).isNotEqualTo(keys.get(2));
        assertThat(json.path("sql").get(0).path("templateKey").asText()).isEqualTo(keys.getFirst());
        assertThat(saved.root().children().getFirst().statements().getFirst().templateKey()).isEqualTo(keys.getFirst());
        assertThat(org.ipro.telemetry.api.OperationTimeline.from(saved).root().positionedSql())
                .extracting(OperationDetails.Statement::templateKey).containsExactlyElementsOf(keys);
    }

    @Test void accountsForTemplateKeysInTheCaptureBudget() {
        var context = context(new TraceLimits(20, 4000, 5296));
        var root = start(context, true);
        execute("select 1", false);
        execute("select 2", false);
        finish(context, root);

        String payload = TreeJsonRenderer.render(root, true);
        assertThat(payload.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(5296);
        var saved = OperationDetailsReader.read(payload);
        assertThat(saved.root().sql().count()).isEqualTo(2);
        assertThat(saved.root().statements()).hasSize(1).allSatisfy(sql -> assertThat(sql.templateKey()).isNotNull());
        assertThat(saved.sqlCapture().droppedExecutions()).isEqualTo(1);
    }

    @Test void readsOldAndMalformedTemplateKeysWithoutLosingStatementTiming() {
        var details = OperationDetailsReader.read("""
                {"schemaVersion":2,"name":"root","spanId":"r","startMs":0,"durationMs":10,"sql":[
                  {"executionId":"old","text":"select prefix","textTruncated":true,"ms":1,"startMs":1,"endMs":2},
                  {"executionId":"invalid","text":"select 1","templateKey":"v1:invalid","ms":1,"startMs":2,"endMs":3},
                  {"executionId":"wrong-type","text":"select 1","templateKey":23,"ms":1,"startMs":3,"endMs":4}
                ]}
                """);
        var statements = details.root().statements();
        assertThat(statements).hasSize(3).allSatisfy(sql -> {
            assertThat(sql.templateKey()).isNull();
            assertThat(sql.hasInterval()).isTrue();
        });
        assertThat(statements.getFirst().limitations()).doesNotContain("INVALID_SQL_TEMPLATE_KEY");
        assertThat(statements.subList(1, 3)).allSatisfy(sql ->
                assertThat(sql.limitations()).contains("INVALID_SQL_TEMPLATE_KEY"));
    }

    @Test void readerDoesNotInventIntervalsAndRejectsCorruptOrForeignOnes() {
        assertThat(new OperationDetails.Statement("old", 1.0).hasInterval()).isFalse();
        assertThat(new OperationDetails.Statement("sql", 1.0, 4.0, 5.0, "x", false, false, java.util.List.of())
                .forOwner(0.0, 3.0).limitations()).contains("SQL_OUTSIDE_OWNER");
        var old = OperationDetailsReader.read("{\"name\":\"old\",\"sql\":[{\"text\":\"select\",\"ms\":1}]}");
        assertThat(old.root().statements().getFirst().hasInterval()).isFalse();
        assertThat(old.root().statements().getFirst().limitations()).contains("SQL_INTERVAL_NOT_RECORDED");
        assertThatThrownBy(() -> new TraceLimits(-1, 0, 4096)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TraceLimits(1, 1, 4095)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void readerDistinguishesRoundingAtOwnerEndFromAnExecutionOutsideIt() {
        var saved = OperationDetailsReader.read("""
                {"schemaVersion":2,"name":"root","spanId":"root","startMs":0,"durationMs":1,"children":[
                  {"name":"owner","spanId":"owner","parentSpanId":"root","startMs":0.3,"durationMs":0.6,"sql":[
                    {"executionId":"touching","text":"select 1","ms":0.2,"startMs":0.7,"endMs":0.9},
                    {"executionId":"outside","text":"select 2","ms":0.200001,"startMs":0.7,"endMs":0.900001}
                  ]}
                ]}
                """);
        var statements = saved.root().children().getFirst().statements();
        var touching = statements.getFirst();
        var outside = statements.getLast();

        assertThat(touching.hasInterval()).isTrue();
        assertThat(touching.endMs()).isEqualTo(0.9);
        assertThat(outside.hasInterval()).isFalse();
        assertThat(outside.limitations()).contains("SQL_OUTSIDE_OWNER");
        assertThat(saved.sqlCapture().capturedIntervals()).isEqualTo(1);
    }

    @Test void readerChecksSavedPositionsDuplicateIdentityAndMissingFields() throws Exception {
        var context = context(TraceLimits.DEFAULT); var root = start(context, true);
        execute("one", false); execute("two", false); finish(context, root);
        var mapper = new ObjectMapper(); var json = mapper.readTree(TreeJsonRenderer.render(root, true));
        var first = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("sql").get(0);
        var second = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("sql").get(1);
        second.put("executionId", first.path("executionId").asText());
        assertThat(OperationDetailsReader.read(json.toString()).root().statements().get(1).limitations())
                .contains("DUPLICATE_SQL_EXECUTION");
        first.put("startMs", "bad");
        assertThat(OperationDetailsReader.read(json.toString()).root().statements().getFirst().limitations())
                .contains("INVALID_SQL_INTERVAL");
        first.remove(java.util.List.of("startMs", "endMs", "executionId", "limitations"));
        var legacy = OperationDetailsReader.read(json.toString()).root().statements().getFirst();
        assertThat(legacy.hasInterval()).isFalse(); assertThat(legacy.startMs()).isNull();
        assertThat(legacy.limitations()).contains("SQL_INTERVAL_NOT_RECORDED");
    }

    @Test void delegatesOtherMonitorEventsAndOriginalJdbcToken() {
        var delegate = org.mockito.Mockito.mock(EventMonitor.class);
        var original = org.mockito.Mockito.mock(org.hibernate.event.monitor.spi.DiagnosticEvent.class);
        org.mockito.Mockito.when(delegate.beginJdbcPreparedStatementExecutionEvent()).thenReturn(original);
        var composite = new SqlExecutionMonitor(delegate);
        var context = context(TraceLimits.DEFAULT); var root = start(context, true);
        var wrapped = composite.beginJdbcPreparedStatementExecutionEvent(); listener.jdbcExecuteStatementStart();
        composite.completeJdbcPreparedStatementExecutionEvent(wrapped, "select delegate"); listener.jdbcExecuteStatementEnd();
        composite.beginSessionOpenEvent(); finish(context, root);
        org.mockito.Mockito.verify(delegate).completeJdbcPreparedStatementExecutionEvent(original, "select delegate");
        org.mockito.Mockito.verify(delegate).beginSessionOpenEvent();
        assertThat(root.getTraceSqls()).extracting(SqlRecord::sql).containsExactly("select delegate");
    }
}
