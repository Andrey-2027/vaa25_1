package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.ipro.telemetry.api.RegistryHealth.State;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceState;
import org.ipro.telemetry.core.DiagnosticRegistry.SessionSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.SessionState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class RegistryPublicationIT {

    @Test
    void h2PublishesAndRecovers() throws Exception {
        verify(new DriverManagerDataSource("jdbc:h2:mem:publisher_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
                "sa", ""), false);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlPublishesAndRecovers() throws Exception {
        verify(new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")), true);
    }

    @Test
    void h2PublishesSessionPagesAndClosesMissingLogins() throws Exception {
        verifySessions(new DriverManagerDataSource("jdbc:h2:mem:sessions_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE", "sa", ""));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlPublishesSessionPagesAndClosesMissingLogins() throws Exception {
        verifySessions(new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")));
    }

    private void verifySessions(DriverManagerDataSource database) throws Exception {
        String schema = "session_publisher_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var control = database.getConnection(); var statement = control.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try (var pool = pool(database, schema)) {
                new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql")).execute(pool);
                control.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(control, true));
                var offline = new AtomicBoolean();
                var source = new DelegatingDataSource(pool) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        if (offline.get()) throw new SQLException("Simulated connection loss", "08006");
                        return super.getConnection();
                    }
                };
                var localTime = new AtomicLong(System.nanoTime() - TimeUnit.SECONDS.toNanos(20));
                Instant wallOrigin = Instant.now();
                long monotonicOrigin = System.nanoTime();
                var presence = new LocalPresenceRegistry(localTime::get,
                        () -> wallOrigin.plusNanos(localTime.get() - monotonicOrigin));
                var sessions = IntStream.range(0, 70).mapToObj(i -> UUID.randomUUID()).toList();
                sessions.forEach(key -> presence.login(key, "same-user", () -> true));
                UUID first = sessions.getFirst();
                UUID tab = UUID.randomUUID();
                presence.openTab(first, tab);
                presence.formChanged(first, tab, "OrdersForm");
                localTime.addAndGet(TimeUnit.SECONDS.toNanos(2));
                presence.observedAction(first, tab);
                localTime.addAndGet(TimeUnit.SECONDS.toNanos(3));
                presence.browserReply(first, tab);
                String completed = UUID.randomUUID().toString();
                presence.rootStarted(first, completed, "order.submit", localTime.get());
                presence.rootFinished(completed, TimeUnit.SECONDS.toNanos(1), true, UUID.randomUUID().toString());
                for (int index = 0; index < 7; index++) {
                    presence.rootStarted(first, UUID.randomUUID().toString(), "form.open?secret=excluded", localTime.get());
                }
                UUID normalLogout = sessions.get(1);
                String report = UUID.randomUUID().toString();
                var unowned = IntStream.range(0, 6).mapToObj(index -> UUID.randomUUID().toString()).toList();
                unowned.forEach(id -> presence.rootStarted(null, id, "batch?secret=excluded", localTime.get()));
                presence.rootStarted(normalLogout, report, "report.generate", localTime.get() - TimeUnit.SECONDS.toNanos(1));
                var identity = new TelemetryRunIdentity("session-publisher", TelemetryRunIdentity.Kind.DEV, "test");
                var run = UUID.fromString(identity.origin().runId());
                var clock = new DbClock(new JdbcTemplate(source));
                var publisher = new RegistryPublication(source, clock, identity, null, Duration.ofMillis(75),
                        Duration.ofSeconds(3), Duration.ofMillis(400), 2, 250, 5, null, Duration.ofDays(7), presence);
                boolean previousEnabled = TelemetryGuard.isEnabled();
                TelemetryGuard.setEnabled(true);
                try {
                    publisher.start();
                    await(() -> sessionCount(jdbc, run, "ACTIVE") == 70);
                    assertThat(jdbc.queryForObject("SELECT capabilities FROM diag_instance WHERE run_id = ?",
                            String.class, run)).isEqualTo("INSTANCE_HEARTBEAT,SESSION_PRESENCE,INSTANCE_OPERATIONS");
                    var registry = clock.dialect(control).requireRegistry();
                    assertThat(registry.readInstances(control, 2, 0, 1).getFirst().snapshot().runningCount()).isEqualTo(6);
                    assertThat(jdbc.queryForObject("SELECT count(DISTINCT published_at) FROM diag_session", Integer.class))
                            .isGreaterThanOrEqualTo(2);
                    var row = jdbc.queryForMap("SELECT * FROM diag_session WHERE session_key = ?", first);
                    assertThat(row).containsEntry("run_id", run).containsEntry("user_id", "same-user")
                            .containsEntry("active_form", "OrdersForm").containsEntry("running_count", 7)
                            .containsEntry("slow_count_15m", 1).containsEntry("error_count_15m", 1);
                    var details = new ObjectMapper().readTree((String) row.get("operation_details"));
                    assertThat(details.path("schemaVersion").asInt()).isEqualTo(2);
                    assertThat(details.path("observed").path("action").asBoolean()).isTrue();
                    assertThat(details.path("observed").path("browser").asBoolean()).isTrue();
                    assertThat(details.path("running").size()).isEqualTo(5);
                    assertThat(details.path("running").get(0).path("label").asText()).isEqualTo("operation");
                    assertThat(details.path("lastCompleted").path("operationId").asText()).isEqualTo(completed);
                    assertThat(details.path("lastCompleted").path("durationMs").asLong()).isEqualTo(1000);
                    assertThat(details.toString()).doesNotContain("secret", tab.toString());
                    Instant login = sessionTime(jdbc, first, "login_at");
                    Instant action = sessionTime(jdbc, first, "last_action_at");
                    Instant browser = sessionTime(jdbc, first, "last_browser_at");
                    assertThat(action).isBetween(login.plusMillis(1750), login.plusMillis(2250));
                    assertThat(browser).isBetween(action.plusMillis(2750), action.plusMillis(3250));
                    var unseen = sessions.getLast();
                    assertThat(sessionTime(jdbc, unseen, "last_action_at")).isNull();
                    assertThat(sessionTime(jdbc, unseen, "last_browser_at")).isNull();
                    var published = sessionTime(jdbc, first, "published_at");
                    assertThat(published).isAfter(browser);

                    presence.logout(normalLogout);
                    await(() -> sessionCount(jdbc, run, "ENDED") == 1);
                    assertThat(jdbc.queryForObject("SELECT end_reason FROM diag_session WHERE session_key = ?",
                            String.class, normalLogout)).isEqualTo("SESSION_CLOSED");
                    assertThat(sessionTime(jdbc, normalLogout, "published_at"))
                            .isBefore(sessionTime(jdbc, normalLogout, "state_changed_at"));
                    var instance = registry.readInstances(control, 2, 0, 1).getFirst().snapshot();
                    assertThat(instance.runningCount()).isEqualTo(7);
                    var instanceDetails = new ObjectMapper().readTree(instance.operationDetails());
                    assertThat(instanceDetails.path("schemaVersion").asInt()).isEqualTo(1);
                    assertThat(instanceDetails.path("running").size()).isEqualTo(5);
                    assertThat(instanceDetails.path("running").get(0).path("operationId").asText()).isEqualTo(report);
                    assertThat(instanceDetails.path("running").get(0).path("label").asText()).isEqualTo("report.generate");
                    assertThat(instanceDetails.path("running").get(0).path("durationMs").asLong()).isEqualTo(1000);
                    assertThat(instanceDetails.toString()).doesNotContain("secret", tab.toString());
                    presence.rootFinished(report, TimeUnit.SECONDS.toNanos(1), false, null);
                    unowned.forEach(id -> presence.rootFinished(id, 0, false, null));
                    await(() -> jdbc.queryForObject("SELECT running_count FROM diag_instance", Integer.class) == 0);
                    assertThat(registry.readInstances(control, 2, 0, 1).getFirst().snapshot().operationDetails()).isNull();

                    offline.set(true);
                    await(() -> publisher.health().state() == State.UNAVAILABLE);
                    sessions.stream().filter(key -> !first.equals(key)).forEach(presence::logout);
                    UUID fresh = UUID.randomUUID();
                    presence.login(fresh, "same-user", () -> true);
                    assertThat(sessionCount(jdbc, run, "ACTIVE")).isEqualTo(69);
                    offline.set(false);
                    await(() -> sessionCount(jdbc, run, "ENDED") == 69 && sessionCount(jdbc, run, "ACTIVE") == 2);
                    assertThat(sessionTime(jdbc, first, "last_action_at"))
                            .isBetween(action.minusMillis(250), action.plusMillis(250));
                    assertThat(sessionTime(jdbc, first, "published_at")).isAfter(published);
                    assertThat(publisher.health().lastPublishedAt()).isAfter(action.plusSeconds(10));

                    presence.login(normalLogout, "same-user", () -> true);
                    var versionBeforeRetry = publisher.health().lastPublishedAt();
                    await(() -> publisher.health().lastPublishedAt().isAfter(versionBeforeRetry));
                    assertThat(sessionCount(jdbc, run, "ENDED")).isEqualTo(69);
                    publisher.publishOnShutdown();
                    assertThat(sessionCount(jdbc, run, "ENDED")).isEqualTo(71);
                    assertThat(jdbc.queryForObject("SELECT end_reason FROM diag_session WHERE session_key = ?",
                            String.class, fresh)).isEqualTo("INSTANCE_STOPPED");
                } finally {
                    TelemetryGuard.setEnabled(previousEnabled);
                    publisher.destroy();
                }
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static int sessionCount(JdbcTemplate jdbc, UUID runId, String state) {
        return jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE run_id = ? AND state = ?",
                Integer.class, runId, state);
    }

    private static Instant sessionTime(JdbcTemplate jdbc, UUID key, String column) {
        var time = jdbc.queryForObject("SELECT " + column + " FROM diag_session WHERE session_key = ?",
                (row, index) -> row.getObject(1, OffsetDateTime.class), key);
        return time == null ? null : time.toInstant();
    }

    private void verify(DriverManagerDataSource database, boolean postgres) throws Exception {
        String schema = "publisher_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var control = database.getConnection(); var statement = control.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try (var pool = pool(database, schema)) {
                new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql")).execute(pool);
                new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql")).execute(pool);
                control.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(control, true));
                String timeoutSql = postgres ? "SHOW lock_timeout" : "SELECT LOCK_TIMEOUT()";
                var poolJdbc = new JdbcTemplate(pool);
                String sessionLockTimeout = poolJdbc.queryForObject(timeoutSql, String.class);
                var offline = new AtomicBoolean();
                var source = new DelegatingDataSource(pool) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        if (offline.get()) {
                            throw new SQLException("private database details", "08006");
                        }
                        return super.getConnection();
                    }
                };
                var sink = mock(AsyncEventSink.class);
                when(sink.getState()).thenReturn(new AsyncEventSink.SinkState(7, 0, 0, 0, 12, 3, null));
                var identity = new TelemetryRunIdentity("DEV тест", TelemetryRunIdentity.Kind.DEV, "1.0@build");
                identity.webServerStarted(51999);
                var clock = new DbClock(new JdbcTemplate(source));
                var publisher = new RegistryPublication(source, clock, identity, sink, Duration.ofMillis(50),
                        Duration.ofMillis(150), Duration.ofMillis(400), 2, 250, 5);
                try {
                    assertThat(publisher.health().state()).isEqualTo(State.STARTING);
                    publisher.start();
                    await(() -> publisher.health().state() == State.ONLINE);
                    checkSnapshot(jdbc, clock, identity);
                    verifyExhaustion(pool, publisher);
                    offline.set(true);
                    await(() -> publisher.health().error() != null && publisher.health().error().contains("08006"));
                    assertThat(publisher.health().error()).doesNotContain("private database details");
                    assertThat(publisher.health().lastPublishedAt()).isNotNull();
                    offline.set(false);
                    await(() -> publisher.health().state() == State.ONLINE);

                    if (postgres) {
                        verifyPostgresLock(control, schema, publisher);
                    }
                    var live = UUID.fromString(identity.origin().runId());
                    var abandoned = seedCleanupFixtures(jdbc, clock, live);
                    publisher.purgeExpiredRegistry();
                    publisher.purgeExpiredRegistry();
                    assertThat(jdbc.queryForList("SELECT run_id FROM diag_instance", UUID.class)).containsExactly(live);
                    assertThat(jdbc.queryForList("SELECT run_id FROM diag_session", UUID.class)).containsExactly(live);
                    assertThat(jdbc.queryForObject("""
                            SELECT last_deleted FROM diag_job_lease WHERE job_name = 'registry-retention' AND epoch = 1
                            """, Integer.class)).isEqualTo(2);

                    publisher.stop();
                    assertThat(poolJdbc.queryForObject(timeoutSql, String.class)).isEqualTo(sessionLockTimeout);
                    long lastUpVersion;
                    try (var idle = pool.getConnection()) {
                        lastUpVersion = version(idle);
                        await(() -> publisher.health().state() == State.STALE);
                        assertThat(version(idle)).isEqualTo(lastUpVersion);
                    }
                    publisher.publishOnShutdown();
                    publisher.publishOnShutdown();
                    assertThat(jdbc.queryForMap("SELECT state, ended_at, snapshot_version FROM diag_instance"))
                            .containsEntry("state", "STOPPED").hasEntrySatisfying("ended_at", value -> assertThat(value).isNotNull())
                            .hasEntrySatisfying("snapshot_version", value -> assertThat((Long) value).isGreaterThan(lastUpVersion));
                    assertThat(jdbc.queryForMap("SELECT run_id, state, end_reason, snapshot_version FROM diag_session"))
                            .containsEntry("run_id", live).containsEntry("state", "ENDED")
                            .containsEntry("end_reason", "INSTANCE_STOPPED").containsEntry("snapshot_version", 2L);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM diag_instance WHERE run_id = ?", Integer.class,
                            abandoned)).isZero();
                } finally {
                    publisher.destroy();
                }
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private UUID seedCleanupFixtures(JdbcTemplate jdbc, DbClock clock, UUID live) {
        UUID abandoned = UUID.randomUUID();
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            var dialect = clock.dialect(connection);
            var registry = dialect.requireRegistry();
            Instant old;
            try (var statement = connection.createStatement()) {
                old = dialect.clock().read(statement).minus(Duration.ofDays(8));
            }
            var owner = new InstanceSnapshot(abandoned, "abandoned", TelemetryRunIdentity.Kind.DEV, "host",
                    1L, null, null, 1, "", InstanceState.UP, 0, 0, 0, null, 1, null, null);
            assertThat(registry.publishInstance(connection, 2, owner, old)).isTrue();
            assertThat(registry.publishSession(connection, 2, oldSession(abandoned, old), old)).isTrue();
            assertThat(registry.publishSession(connection, 2, oldSession(live, old), old)).isTrue();
            return null;
        });
        return abandoned;
    }

    private SessionSnapshot oldSession(UUID runId, Instant old) {
        return new SessionSnapshot(UUID.randomUUID(), runId, "alice", old, old, null, null, 0,
                null, null, null, SessionState.ACTIVE, null, 1);
    }

    private void checkSnapshot(JdbcTemplate jdbc, DbClock clock, TelemetryRunIdentity identity) {
        var row = jdbc.queryForMap("SELECT * FROM diag_instance");
        assertThat(row).containsEntry("run_id", UUID.fromString(identity.origin().runId()))
                .containsEntry("instance_id", "DEV тест").containsEntry("kind", "DEV")
                .containsEntry("port", 51999).containsEntry("build", "1.0@build")
                .containsEntry("state", "UP").containsEntry("protocol_version", 1)
                .containsEntry("capabilities", "INSTANCE_HEARTBEAT,WRITER_COUNTERS")
                .containsEntry("queue_depth", 7).containsEntry("dropped_events", 12L)
                .containsEntry("write_errors", 3L);
        assertThat(row.get("clock_age_ms")).isNotNull();
        assertThat(clock.reading().quality()).isEqualTo(DbClock.Quality.SYNCED);
    }

    private void verifyExhaustion(HikariDataSource pool, RegistryPublication publisher) throws Exception {
        Instant lastPublished;
        try (var busy = pool.getConnection()) {
            lastPublished = publisher.health().lastPublishedAt();
            long version = version(busy);
            await(() -> publisher.health().state() == State.UNAVAILABLE);
            assertThat(publisher.health().lastPublishedAt()).isEqualTo(lastPublished);
            assertThat(version(busy)).isEqualTo(version);
        }
        await(() -> publisher.health().state() == State.ONLINE);
        assertThat(publisher.health().lastPublishedAt()).isAfter(lastPublished);
    }

    private void verifyPostgresLock(Connection control, String schema, RegistryPublication publisher) throws Exception {
        control.setSchema(schema);
        control.setAutoCommit(false);
        try (var statement = control.createStatement()) {
            statement.executeUpdate("UPDATE diag_instance SET state = 'UP'");
            await(() -> publisher.health().error() != null && publisher.health().error().contains("55P03"));
        } finally {
            control.rollback();
            control.setAutoCommit(true);
        }
        await(() -> publisher.health().state() == State.ONLINE);
    }

    private static long version(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT snapshot_version FROM diag_instance")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static HikariDataSource pool(DriverManagerDataSource database, String schema) {
        var config = new HikariConfig();
        config.setDataSource(database);
        config.setSchema(schema);
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(350);
        return new HikariDataSource(config);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline >= 0) {
                throw new AssertionError("Timed out waiting for registry publication");
            }
            Thread.sleep(10);
        }
    }
}
