package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.TelemetryEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class OperationOutputTest {

    @TempDir
    Path traceDirectory;

    @Test
    void actionEventUsesSubtreeSqlAndMatchesPayload() {
        Operation operation = OperationDetailsTest.nestedOperation();
        operation.setEventType(EventType.ACTION);
        RecordingSink sink = new RecordingSink();
        new SlowOperationHandler(500, 5, sink).onOperationComplete(operation);

        assertThat(sink.events).hasSize(1);
        TelemetryEvent event = sink.events.getFirst();
        var details = OperationDetailsReader.read(event.payload());
        assertThat(event.sqlCount()).isEqualTo(4);
        assertThat(event.sqlTotalMs()).isEqualTo(14L);
        assertThat(event.sqlCount()).isEqualTo(details.root().sql().count());
        assertThat(details.operationId()).isEqualTo(operation.getOperationId());
    }

    @Test
    void failedActionAndTraceStoreTheSameStructuredErrorAlongsideTheTree() {
        var sink = new RecordingSink();
        var context = new OperationContext(new PerfCounterStore(60), () -> "admin", operation -> {
            new SlowOperationHandler(500, 5, sink).onOperationComplete(operation);
            new TraceDumpHandler(sink, 5).onOperationComplete(operation);
        }, 500);
        try (var action = context.beginOperation("save")) {
            context.currentOperation().setTraceActive(true);
            action.fail(new IllegalStateException("save failed", new java.sql.SQLException("duplicate key", "23505")));
        }

        assertThat(sink.events).extracting(TelemetryEvent::type).containsExactly(EventType.ACTION, EventType.TRACE);
        var action = sink.events.getFirst();
        var error = OperationDetailsReader.readError(action.payload());
        assertThat(action.errorMessage()).isEqualTo("java.lang.IllegalStateException: save failed");
        assertThat(error.diagnosticCode()).isEqualTo("23505");
        assertThat(OperationDetailsReader.readError(sink.events.getLast().payload())).isEqualTo(error);
        assertThat(OperationDetailsReader.readOccurrence(action.payload()))
                .isEqualTo(OperationDetailsReader.readOccurrence(sink.events.getLast().payload()));
        assertThat(OperationDetailsReader.readOccurrence(action.payload()).operationId()).isNotBlank();
        assertThat(OperationDetailsReader.read(action.payload()).root().failed()).isTrue();
    }

    @Test
    void errorDetailsRespectTheOperationPayloadBudget() throws Exception {
        var limits = new org.ipro.telemetry.api.TraceLimits(20, 100, 4096);
        var operation = new Operation("save", "trace", "admin", null, Operation.defaultOrigin(), limits);
        operation.setTraceActive(true);
        operation.setDurationNanos(1_000_000);
        operation.setFailed(true);
        Throwable failure = new IllegalStateException("failure");
        for (int index = 0; index < 6; index++) {
            failure = new IllegalArgumentException("д".repeat(320), failure);
        }
        operation.recordFailure(failure);

        String payload = TreeJsonRenderer.render(operation, true);
        assertThat(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4096);
        assertThat(OperationDetailsReader.read(payload).root().failed()).isTrue();
        assertThat(OperationDetailsReader.readOccurrence(payload).occurrenceId()).isEqualTo(operation.occurrence().occurrenceId());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(payload);
        assertThat(json.path("errorDetailsOmitted").asBoolean() || json.path("errorDetails").path("stackTruncated").asBoolean())
                .isTrue();
    }

    @Test
    void traceEventKeepsTheTreeAndTotalsWithoutCreatingFiles() throws Exception {
        Operation operation = OperationDetailsTest.nestedOperation();
        operation.setTraceActive(true);
        RecordingSink sink = new RecordingSink();
        new TraceDumpHandler(sink, traceDirectory.toString(), 5).onOperationComplete(operation);
        try (var files = Files.list(traceDirectory)) { assertThat(files).isEmpty(); }

        TelemetryEvent event = sink.events.getFirst();
        assertThat(event.type()).isEqualTo(EventType.TRACE);
        assertThat(event.sqlCount()).isEqualTo(4);
        assertThat(event.sqlTotalMs()).isEqualTo(14L);
        var details = OperationDetailsReader.read(event.payload());
        assertThat(details.root().selfMs()).isEqualTo(20.0);
        assertThat(TraceFileRenderer.render(operation))
                .contains("sqlCount=4", "selfMs=20.0", "operationId=" + operation.getOperationId(),
                        "instanceId=installation", "runId=run", "build=build");
        assertThat(TreeRenderer.render(operation)).contains("4 sql", "self=20.00", "    B:");
    }

    @Test
    void textRenderersKeepLegacyFieldsInPlaceAndAppendTimingDetails() {
        var operation = new Operation("legacy-action", "legacy-trace", "admin", "legacy-session");
        operation.setDurationNanos(10_123_456);
        operation.addSql(1_234_567);
        operation.traceSql("select 'совместимость'", 1_234_567);
        operation.setFailed(true);
        operation.setErrorMessage("legacy failure");
        operation.recordContext(MdcKeys.ENTITY, "Example");
        operation.recordContext(MdcKeys.ENTITY_ID, "42");
        operation.recordContext(MdcKeys.ENTITY_DATA, "{\"name\":\"Болт\"}");

        assertThat(TreeRenderer.render(operation))
                .startsWith("OP legacy-action: 10.12 ms [1 sql, 1.23 ms] [FAILED]; self=10.12\n");
        assertThat(TraceFileRenderer.render(operation)).contains(
                "TRACE traceId=legacy-trace user=admin\n",
                "\n  operation: legacy-action  durationMs=10.12  sqlCount=1  entity=Example  entityId=42\n",
                "\n  operationId=" + operation.getOperationId(),
                "\n  ERROR: legacy failure\n",
                "\n  legacy-action  durationMs=10.12  sqlCount=1  FAILED  selfMs=10.123456  ownSqlCount=1\n",
                "\n    SQL (1.23 ms): select 'совместимость'\n",
                "\n      interval=unknown", "\n  entityData: {\"name\":\"Болт\"}\n");
    }

    @Test
    void traceDoesNotCreateFormerDirectoryOrRequireAValidPath() {
        Operation operation = OperationDetailsTest.nestedOperation();
        operation.setTraceActive(true);
        RecordingSink sink = new RecordingSink();
        Path missingDirectory = traceDirectory.resolve("not-created");
        new TraceDumpHandler(sink, missingDirectory.toString(), 5).onOperationComplete(operation);
        assertThat(missingDirectory).doesNotExist();
        assertThat(sink.events).hasSize(1);
        new TraceDumpHandler(sink, "\u0000", 5).onOperationComplete(operation);
        assertThat(sink.events).hasSize(2);
    }

    @Test
    void nonTraceOperationDoesNotProduceTraceEvent() {
        Operation operation = OperationDetailsTest.nestedOperation();
        RecordingSink sink = new RecordingSink();
        new TraceDumpHandler(sink, 5).onOperationComplete(operation);
        assertThat(sink.events).isEmpty();
    }

    @Test
    void retentionLeavesExistingTraceFilesUntouchedAndStillPurgesExpiredSettings() throws Exception {
        Path oldFile = traceDirectory.resolve("trace_previous.txt");
        Files.writeString(oldFile, "existing trace");
        Files.setLastModifiedTime(oldFile, FileTime.fromMillis(0));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        new RetentionPurgeJob(jdbc, traceDirectory.toString(), 0, 0, 0, 1, 0).purge();
        assertThat(Files.readString(oldFile)).isEqualTo("existing trace");
        verify(jdbc).update(eq("DELETE FROM trace_settings WHERE trace_until < ?"), any(java.sql.Timestamp.class));
        verifyNoMoreInteractions(jdbc);
    }

    private static final class RecordingSink implements EventSink {
        private final List<TelemetryEvent> events = new ArrayList<>();
        @Override public void accept(TelemetryEvent event) { events.add(event); }
        @Override public void acceptDurable(TelemetryEvent event) { events.add(event); }
        @Override public void acceptStats(AggregateStats stats) { }
        @Override public void flush() { }
    }
}
