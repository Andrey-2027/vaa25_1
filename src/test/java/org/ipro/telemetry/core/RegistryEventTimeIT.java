package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

class RegistryEventTimeIT {
    @Test
    void h2KeepsEventTimesAcrossRollbackAndSleep() throws Exception {
        verify(new DriverManagerDataSource("jdbc:h2:mem:event_time_" + UUID.randomUUID()
                + ";DATABASE_TO_LOWER=TRUE", "sa", ""));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlKeepsEventTimesAcrossRollbackAndSleep() throws Exception {
        verify(new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")));
    }

    private void verify(DriverManagerDataSource source) throws Exception {
        String schema = "event_time_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                ScriptUtils.executeSqlScript(connection, new FileSystemResource("scripts/telemetry-registry-postgresql.sql"));
                var validation = new org.hibernate.cfg.Configuration()
                        .addAnnotatedClass(Class.forName("org.ipro.telemetry.model.DiagnosticInstanceEntity"))
                        .addAnnotatedClass(Class.forName("org.ipro.telemetry.model.DiagnosticSessionEntity"))
                        .setProperty("hibernate.hbm2ddl.auto", "validate")
                        .setProperty("hibernate.default_schema", schema);
                validation.getProperties().put("hibernate.connection.datasource",
                        new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true));
                try (var factory = validation.buildSessionFactory()) {
                    assertThat(factory.isOpen()).isTrue();
                }
                var registry = TelemetrySqlDialect.detect(connection).requireRegistry();
                UUID run = UUID.randomUUID(), key = UUID.randomUUID(), tab = UUID.randomUUID();
                Instant start = Instant.parse("2026-12-11T12:00:00Z");
                var nanos = new AtomicLong(Duration.ofSeconds(100).toNanos());
                var wall = new AtomicReference<>(start);
                var clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2,
                        nanos::get, wall::get);
                var presence = new LocalPresenceRegistry(clock);
                presence.login(key, "alice", () -> true);
                presence.openTab(key, tab);
                presence.observedAction(key, tab);
                presence.rootStarted(key, "save", "order.save", nanos.get());
                presence.rootFinished("save", 100, false, null);
                var sample = new DbClock.Sample(start, nanos.get(), nanos.get(), wall.get(), 0, 1000);
                var publication = presence.snapshotForPublication(null, 64).sessions().getFirst();
                var first = RegistryPublication.sessionRow(publication, sample, run, 1);
                connection.setAutoCommit(false);
                assertThat(registry.publishInstance(connection, 2, instance(run, 1), start)).isTrue();
                registry.publishActiveSessions(connection, 2, List.of(first), start);
                connection.rollback();
                assertThat(registry.readSessions(connection, 2, run, 0, 10)).isEmpty();

                // Retry after a modelled suspend; the first transaction did not commit any row.
                wall.updateAndGet(value -> value.plusSeconds(7200));
                var resumed = new DbClock.Sample(start.plusSeconds(7200), nanos.get(), nanos.get(), wall.get(), 0, 1000);
                clock.acceptRegistrySample(resumed);
                var retried = RegistryPublication.sessionRow(publication, resumed, run, 2);
                assertThat(registry.publishInstance(connection, 2, instance(run, 2), resumed.dbTime())).isTrue();
                registry.publishActiveSessions(connection, 2, List.of(retried), resumed.dbTime());
                connection.commit();
                var stored = registry.readSessions(connection, 2, run, 0, 10).getFirst();
                assertThat(stored.snapshot().loginAt()).isEqualTo(start);
                assertThat(stored.snapshot().lastActionAt()).isEqualTo(start);
                assertThat(stored.snapshot().lastBrowserAt()).isEqualTo(start);
                assertThat(stored.publishedAt()).isEqualTo(start.plusSeconds(7200));
                assertThat(new ObjectMapper().readTree(stored.snapshot().operationDetails())
                        .path("lastCompleted").path("completedAt").asText()).isEqualTo(start.toString());

                // A different login had never received a usable sample before the discontinuity.
                var unknown = new LocalPresenceRegistry(nanos::get, () -> start);
                UUID unknownKey = UUID.randomUUID(), unknownTab = UUID.randomUUID();
                unknown.login(unknownKey, "bob", () -> true);
                unknown.openTab(unknownKey, unknownTab);
                unknown.observedAction(unknownKey, unknownTab);
                var unknownRow = RegistryPublication.sessionRow(
                        unknown.snapshotForPublication(null, 64).sessions().getFirst(), resumed, run, 3);
                assertThat(unknownRow.loginAt()).isNull();
                assertThat(registry.publishInstance(connection, 2, instance(run, 3), resumed.dbTime())).isTrue();
                registry.publishActiveSessions(connection, 2, List.of(unknownRow), resumed.dbTime());
                connection.commit();
                var missingTime = registry.readSessions(connection, 2, run, 0, 10).stream()
                        .filter(row -> row.snapshot().sessionKey().equals(unknownKey)).findFirst().orElseThrow().snapshot();
                assertThat(missingTime.loginAt()).isNull();
                assertThat(missingTime.lastActionAt()).isNull();
                assertThat(new ObjectMapper().readTree(missingTime.operationDetails())
                        .path("observed").path("action").asBoolean()).isTrue();
                connection.rollback();
                connection.setAutoCommit(true);
            } finally {
                if (!connection.getAutoCommit()) connection.rollback();
                connection.setAutoCommit(true);
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static InstanceSnapshot instance(UUID run, long version) {
        return new InstanceSnapshot(run, "time-test", TelemetryRunIdentity.Kind.DEV, "test", 1, null,
                null, 1, "SESSION_PRESENCE", InstanceState.UP, 0, 0, 0, 0L, version, 0, null);
    }
}
