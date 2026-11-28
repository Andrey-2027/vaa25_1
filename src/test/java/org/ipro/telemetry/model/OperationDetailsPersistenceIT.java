package org.ipro.telemetry.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.core.AsyncEventSink;
import org.ipro.telemetry.core.Frame;
import org.ipro.telemetry.core.Operation;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.SlowOperationHandler;
import org.ipro.telemetry.core.TelemetryBridge;
import org.ipro.vaadin.telemetry.TelemetryErrorHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Actual sink round trips, isolated in connection-local temporary tables. */
class OperationDetailsPersistenceIT {

    @Test
    void h2PreservesV2AndLegacyPayloads() {
        roundTrip("jdbc:h2:mem:diagnostics_" + UUID.randomUUID() + ";MODE=PostgreSQL", "sa", "", false);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlPreservesV2AndLegacyPayloads() {
        roundTrip(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"), true);
    }

    private void roundTrip(String url, String user, String password, boolean postgres) {
        SingleConnectionDataSource source = new SingleConnectionDataSource(url, user, password, true);
        var previousMdc = MDC.getCopyOfContextMap();
        try {
            JdbcTemplate jdbc = new JdbcTemplate(source);
            jdbc.execute("""
                    CREATE TEMPORARY TABLE operation_log (
                        event_type varchar(32), level varchar(16), started_at timestamp with time zone,
                        duration_ms double precision, trace_id varchar(64), user_id varchar(64),
                        session_id varchar(64), operation varchar(255), entity varchar(255), entity_id varchar(64),
                        sql_count integer, sql_total_ms double precision, n1 boolean, error_message text, payload text)
                    """);
            try (AsyncEventSink sink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(source), 64)) {
                Origin origin = new Origin("persistence-test", UUID.randomUUID().toString(), "dg2-01");
                OperationContext context = new OperationContext(new PerfCounterStore(60), () -> "admin",
                        new SlowOperationHandler(500, 5, sink), 500, origin);
                var measurement = context.beginMeasure("root", java.util.Map.of("entity", "Example", "pageSize", "50"));
                Operation root = context.currentOperation();
                root.setEventType(EventType.ACTION);
                root.addSql(3_000_000);
                Frame a = context.beginFrame("A");
                a.addSql(4_000_000);
                Frame b = context.beginFrame("B");
                b.addSql(5_000_000);
                b.addSql(2_000_000);
                context.endFrame(b, 60_000_000, null);
                context.endFrame(a, 80_000_000, null);
                context.endFrame(root, 100_000_000, new IllegalStateException("controlled test failure"));
                measurement.close();

                String payload = jdbc.queryForObject("SELECT payload FROM operation_log WHERE trace_id = ?",
                        String.class, root.getTraceId());
                var saved = OperationDetailsReader.read(payload);
                var error = OperationDetailsReader.readError(payload);
                assertThat(error.rootCauseType()).isEqualTo(IllegalStateException.class.getName());
                assertThat(error.causes().getFirst().message()).isEqualTo("controlled test failure");
                var occurrence = OperationDetailsReader.readOccurrence(payload);
                assertThat(occurrence.operationId()).isEqualTo(root.getOperationId());
                assertThat(occurrence.traceId()).isEqualTo(root.getTraceId());
                assertThat(occurrence.occurrenceId()).isNotBlank();
                assertThat(saved.schemaVersion()).isEqualTo(2);
                assertThat(saved.operationId()).isEqualTo(root.getOperationId());
                assertThat(saved.origin()).isEqualTo(origin);
                assertThat(saved.root().context()).containsEntry("pageSize", "50");
                assertThat(saved.root().selfMs()).isEqualTo(20.0);
                assertThat(saved.root().children().getFirst().selfMs()).isEqualTo(20.0);
                assertThat(saved.root().children().getFirst().children().getFirst().selfMs()).isEqualTo(60.0);
                assertThat(jdbc.queryForObject("SELECT sql_count FROM operation_log WHERE trace_id = ?",
                        Integer.class, root.getTraceId())).isEqualTo(4);
                assertThat(jdbc.queryForObject("SELECT sql_total_ms FROM operation_log WHERE trace_id = ?",
                        Double.class, root.getTraceId())).isEqualTo(14.0);
                if (postgres) {
                    assertThat(jdbc.queryForObject("SELECT payload::jsonb #>> '{context,pageSize}' FROM operation_log WHERE trace_id = ?",
                            String.class, root.getTraceId())).isEqualTo("50");
                    assertThat(jdbc.queryForObject("""
                            SELECT payload::jsonb #>> '{children,0,children,0,name}'
                            FROM operation_log WHERE trace_id = ?
                            """, String.class, root.getTraceId())).isEqualTo("B");
                }

                String legacy = "{\"name\":\"old\",\"durationMs\":100,\"sqlCount\":1,\"children\":[]}";
                sink.acceptDurable(new TelemetryEvent(EventType.ACTION, "INFO", Instant.now(), 100L,
                        "legacy-probe", "admin", null, "old", null, null, 1, 3L, false, null, legacy));
                String legacyStored = jdbc.queryForObject("SELECT payload FROM operation_log WHERE trace_id = ?",
                        String.class, "legacy-probe");
                assertThat(legacyStored).isEqualTo(legacy);
                assertThat(OperationDetailsReader.read(legacyStored).root().selfMs()).isNull();
                assertThat(OperationDetailsReader.readError(legacyStored)).isNull();
                assertThat(OperationDetailsReader.readOccurrence(legacyStored)).isNull();
                verifyCorrelatedRows(jdbc, sink, context);
                assertThat(sink.getState().failedBatches()).isZero();
            }
        } finally {
            source.destroy();
            if (previousMdc == null) MDC.clear(); else MDC.setContextMap(previousMdc);
        }
    }

    private void verifyCorrelatedRows(JdbcTemplate jdbc, AsyncEventSink sink, OperationContext context) {
        var previousSink = TelemetryBridge.getSink();
        TelemetryBridge.setSink(sink);
        String traceId = "bf6e5482-8c3d-477d-8c59-cb7ad683ef4a";
        MDC.put(org.ipro.telemetry.core.MdcKeys.TRACE_ID, traceId);
        try (var request = ErrorOccurrences.openRequest(traceId)) {
            var failure = new IllegalStateException("controlled duplicate report");
            try (var action = context.beginOperation("correlation-probe")) {
                action.fail(failure);
            }
            new TelemetryErrorHandler().error(new com.vaadin.flow.server.ErrorEvent(
                    new IllegalArgumentException("UI wrapper", failure)));
        } finally {
            if (previousSink == null) TelemetryBridge.clearSink(sink); else TelemetryBridge.setSink(previousSink);
        }
        var payloads = jdbc.queryForList("""
                SELECT payload FROM operation_log WHERE trace_id = ? AND operation IN ('correlation-probe', 'ui:error')
                """, String.class, traceId);
        assertThat(payloads).hasSize(2);
        var occurrences = payloads.stream().map(OperationDetailsReader::readOccurrence).toList();
        assertThat(occurrences.getFirst().operationId()).isNotBlank();
        assertThat(occurrences.getFirst().traceId()).isEqualTo(traceId);
        assertThat(occurrences).containsOnly(occurrences.getFirst());
    }
}
