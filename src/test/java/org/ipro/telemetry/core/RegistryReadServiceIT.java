package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.RegistryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class RegistryReadServiceIT {
    @Test
    void h2ReadsBoundedConsistentRegistryWithoutJournal() throws Exception {
        try (var db = fixture(false)) { verifyReads(db); }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlReadsBoundedConsistentRegistryWithoutJournal() throws Exception {
        try (var db = fixture(true)) { verifyReads(db); }
    }

    private void verifyReads(Fixture db) throws Exception {
        var previous = SecurityContextHolder.getContext();
        try {
            admin();
            var empty = db.read(5000, RegistryReader.Request.current());
            assertThat(empty.availability()).isEqualTo(RegistryReader.Availability.AVAILABLE);
            assertThat(empty.readAt()).isNotNull();
            assertThat(empty.instances()).isEmpty();
            assertThat(empty.sessions()).isEmpty();
            db.assertReadAndRestored(3);

            var now = empty.readAt().truncatedTo(ChronoUnit.MICROS);
            var fresh = db.instance(now, "UP");
            var noSessions = db.instance(now, "UP");
            var silent = db.instance(now.minusSeconds(61), "UP");
            var tooOld = db.instance(now.minusSeconds(13 * 3600), "UP");
            var stopped = db.instance(now, "STOPPED");
            String observed = "{\"schemaVersion\":2,\"observed\":{\"action\":true,\"browser\":false},\"running\":[]}";
            String legacy = "{\"schemaVersion\":1,\"running\":[]}";
            var unknown = db.session(fresh, "same-user", "ACTIVE", now, now, observed);
            var oldFormat = db.session(fresh, "same-user", "ACTIVE", now, null, legacy);
            var closing = db.session(silent, "other-user", "CLOSING", now, now, null);
            var revoked = db.session(silent, "other-user", "CLOSING", now, now, null);
            db.session(fresh, "same-user", "ENDED", now, now, null);
            db.session(fresh, "old-snapshot", "ACTIVE", now.minusSeconds(13 * 3600), now.minusSeconds(13 * 3600), null);
            db.session(fresh, "old-legacy", "ACTIVE", now.minusSeconds(13 * 3600), null, legacy);
            db.session(tooOld, "hidden", "ACTIVE", now, now, null);
            db.session(stopped, "hidden", "ACTIVE", now, now, null);

            var current = db.read(7, RegistryReader.Request.current());
            assertThat(current.instances()).extracting(RegistryReader.Instance::runId)
                    .containsExactlyInAnyOrder(fresh, noSessions, silent);
            assertThat(current.sessions()).extracting(RegistryReader.Session::sessionKey)
                    .containsExactlyInAnyOrder(unknown, oldFormat, closing, revoked);
            assertThat(current.userCount()).isEqualTo(2);
            assertThat(current.sessions()).allSatisfy(session ->
                    assertThat(current.instances()).anyMatch(instance -> instance.runId().equals(session.runId())));
            var value = current.sessions().stream().filter(row -> row.sessionKey().equals(unknown)).findFirst().orElseThrow();
            assertThat(value.loginAt()).isNull();
            assertThat(value.lastActionAt()).isNull();
            assertThat(value.lastBrowserAt()).isNull();
            assertThat(value.operationDetails()).isEqualTo(observed);
            assertThat(value.slowCount15m()).isNull();
            assertThat(current.sessions()).filteredOn(row -> row.sessionKey().equals(oldFormat))
                    .extracting(RegistryReader.Session::operationDetails).containsExactly(legacy);
            assertThat(current.instances()).allSatisfy(row -> {
                assertThat(row.capabilities()).containsExactlyInAnyOrder("INSTANCE_HEARTBEAT", "SESSION_PRESENCE");
                assertThat(row.runningCount()).isNull();
                assertThat(row.queueDepth()).isEqualTo(3);
                assertThat(row.writeErrors()).isEqualTo(2);
            });
            assertThatThrownBy(() -> current.sessions().clear()).isInstanceOf(UnsupportedOperationException.class);
            db.assertReadAndRestored(3);

            assertThatThrownBy(() -> db.read(6, RegistryReader.Request.current()))
                    .isInstanceOfSatisfying(RegistryReader.LimitExceededException.class,
                            failure -> assertThat(failure.maximumRows()).isEqualTo(6));
            db.assertReadAndRestored(3);
            assertThatThrownBy(() -> db.read(2, RegistryReader.Request.current()))
                    .isInstanceOf(RegistryReader.LimitExceededException.class);
            db.assertReadAndRestored(2);

            db.jdbc.update("DELETE FROM diag_session");
            db.jdbc.update("DELETE FROM diag_instance");
            var from = now.minusSeconds(3600);
            var to = now.minusSeconds(1800);
            var ownerOutsidePeriod = db.instance(now, "STOPPED");
            var emptyInsidePeriod = db.instance(from, "UP");
            db.instance(to, "STOPPED"); // exclusive upper boundary
            var ended = db.session(ownerOutsidePeriod, "old", "ENDED", from, now, observed);
            var legacyActive = db.session(ownerOutsidePeriod, "old", "ACTIVE", from, null, legacy);
            db.session(ownerOutsidePeriod, "excluded", "ACTIVE", from, to, null);
            db.session(ownerOutsidePeriod, "excluded", "ENDED", to, from, null);
            var retained = db.read(4, RegistryReader.Request.retained(from, to));
            assertThat(retained.instances()).extracting(RegistryReader.Instance::runId)
                    .containsExactlyInAnyOrder(ownerOutsidePeriod, emptyInsidePeriod);
            assertThat(retained.sessions()).extracting(RegistryReader.Session::sessionKey)
                    .containsExactlyInAnyOrder(ended, legacyActive);
            db.assertReadAndRestored(3);

            db.jdbc.update("DROP TABLE diag_session");
            assertThatThrownBy(() -> db.read(5000, RegistryReader.Request.current())).isInstanceOf(DataAccessException.class);
            // H2 rejects the missing table during prepareStatement, before a third executeQuery.
            db.assertReadAndRestored(db.postgres ? 3 : 2);
        } finally { SecurityContextHolder.setContext(previous); }
    }

    @Test
    void h2KeepsThreeSelectsForThousandSessionsWithRealDetails() throws Exception {
        try (var db = fixture(false)) { verifySize(db); }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlKeepsThreeSelectsForThousandSessionsWithRealDetails() throws Exception {
        try (var db = fixture(true)) { verifySize(db); }
    }

    private void verifySize(Fixture db) throws Exception {
        var previous = SecurityContextHolder.getContext();
        try {
            admin();
            var now = Instant.now();
            var run = db.instance(now, "UP");
            String item = "{\"operationId\":\"" + UUID.randomUUID()
                    + "\",\"label\":\"report.generate\",\"elapsedMs\":123456}";
            String details = "{\"schemaVersion\":2,\"observed\":{\"action\":true,\"browser\":true},\"running\":["
                    + String.join(",", java.util.Collections.nCopies(5, item)) + "],\"lastCompleted\":" + item + "}";
            db.connection.setAutoCommit(false);
            try {
                for (int i = 0; i < 1000; i++) db.session(run, "user-" + i, "ACTIVE", now, now, details);
                db.connection.commit();
            } finally { db.connection.setAutoCommit(true); }
            long start = System.nanoTime();
            var snapshot = db.read(5000, RegistryReader.Request.current());
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertThat(snapshot.sessions()).hasSize(1000);
            assertThat(snapshot.userCount()).isEqualTo(1000);
            assertThat(snapshot.sessions()).allSatisfy(row -> assertThat(row.operationDetails()).isEqualTo(details));
            db.assertReadAndRestored(3);
            System.out.printf("Registry read %s: 1001 rows, 3 data/time SELECTs, details=%d bytes, elapsed=%d ms%n",
                    db.postgres ? "PostgreSQL" : "H2", details.getBytes(java.nio.charset.StandardCharsets.UTF_8).length * 1000L,
                    elapsedMillis);
        } finally { SecurityContextHolder.setContext(previous); }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlDoesNotMixCommitsAndBoundsLockWait() throws Exception {
        try (var db = fixture(true)) {
            var previous = SecurityContextHolder.getContext();
            try {
                admin();
                var now = Instant.now();
                var run = db.instance(now, "UP");
                var session = db.session(run, "before", "ACTIVE", now, now, null);
                db.afterInstances = () -> {
                    try (var writer = db.otherConnection()) {
                        writer.setAutoCommit(false);
                        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(writer, true));
                        jdbc.update("UPDATE diag_instance SET build='after' WHERE run_id=?", run);
                        jdbc.update("UPDATE diag_session SET user_id='after' WHERE session_key=?", session);
                        writer.commit();
                    } catch (SQLException failure) { throw new RuntimeException(failure); }
                };
                var snapshot = db.read(5000, RegistryReader.Request.current());
                assertThat(snapshot.instances().getFirst().build()).isEqualTo("before");
                assertThat(snapshot.sessions().getFirst().userId()).isEqualTo("before");
                db.assertReadAndRestored(3);
                var next = db.read(5000, RegistryReader.Request.current());
                assertThat(next.instances().getFirst().build()).isEqualTo("after");
                assertThat(next.sessions().getFirst().userId()).isEqualTo("after");
                db.assertReadAndRestored(3);

                try (var blocker = db.otherConnection(); var statement = blocker.createStatement()) {
                    blocker.setAutoCommit(false);
                    statement.execute("LOCK TABLE diag_session IN ACCESS EXCLUSIVE MODE");
                    long start = System.nanoTime();
                    assertThatThrownBy(() -> db.read(5000, RegistryReader.Request.current()))
                            .isInstanceOf(DataAccessException.class);
                    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
                    db.assertReadAndRestored(3);
                    blocker.rollback();
                }
                assertThat(db.read(5000, RegistryReader.Request.current()).sessions()).hasSize(1);
                db.assertReadAndRestored(3);
            } finally { SecurityContextHolder.setContext(previous); }
        }
    }

    private static void admin() {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken("admin", "unused",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context);
    }

    private static Fixture fixture(boolean postgres) throws Exception {
        var database = postgres ? new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"))
                : new DriverManagerDataSource("jdbc:h2:mem:registry_read_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        return new Fixture(database, postgres);
    }

    private static final class Fixture implements AutoCloseable {
        private final DriverManagerDataSource database;
        private final boolean postgres;
        private final String schema = "registry_read_" + UUID.randomUUID().toString().replace("-", "");
        private final Connection connection;
        private final JdbcTemplate jdbc;
        private final SingleConnectionDataSource observedSource;
        private final DbClock clock;
        private final List<String> queries = new ArrayList<>();
        private final int originalIsolation;
        private final int originalNetworkTimeout;
        private final String originalWaitSettings;
        private Runnable afterInstances;

        private Fixture(DriverManagerDataSource database, boolean postgres) throws Exception {
            this.database = database;
            this.postgres = postgres;
            connection = database.getConnection();
            originalIsolation = connection.getTransactionIsolation();
            originalNetworkTimeout = connection.getNetworkTimeout();
            try (var statement = connection.createStatement()) { statement.execute("CREATE SCHEMA " + schema); }
            connection.setSchema(schema);
            jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"))
                    .execute(jdbc.getDataSource());
            originalWaitSettings = waitSettings();
            var observed = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        try {
                            var result = method.invoke(connection, args);
                            if (result instanceof Statement statement) {
                                String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : null;
                                return observe(statement, sql);
                            }
                            return result;
                        } catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
            observedSource = new SingleConnectionDataSource(observed, true);
            clock = new DbClock(observedSource, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
        }

        private Object observe(Statement statement, String preparedSql) {
            return Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{statement instanceof PreparedStatement ? PreparedStatement.class : Statement.class},
                    (proxy, method, args) -> {
                        String sql = preparedSql != null ? preparedSql
                                : args != null && args.length > 0 && args[0] instanceof String text ? text : "";
                        boolean data = method.getName().startsWith("execute") && sql.stripLeading().startsWith("SELECT")
                                && !sql.contains("set_config(") && !sql.contains("LOCK_TIMEOUT()");
                        if (data) {
                            queries.add(sql);
                            assertThat(connection.getAutoCommit()).isFalse();
                            if (postgres) assertThat(connection.isReadOnly()).isTrue();
                            assertThat(connection.getTransactionIsolation()).isEqualTo(postgres
                                    ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_SERIALIZABLE);
                            assertThat(statement.getQueryTimeout()).isBetween(1, 2);
                        }
                        try {
                            var result = method.invoke(statement, args);
                            if (data && sql.contains("FROM diag_instance i WHERE") && afterInstances != null) {
                                var action = afterInstances;
                                afterInstances = null;
                                action.run();
                            }
                            return result;
                        } catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
        }

        private RegistryReader.Snapshot read(int limit, RegistryReader.Request request) {
            queries.clear();
            return new RegistryReadService(observedSource, clock, true, Duration.ofHours(12), limit, 2, 500, 5).read(request);
        }

        private void assertReadAndRestored(int selects) throws SQLException {
            assertThat(queries).hasSize(selects).allSatisfy(sql ->
                    assertThat(sql).doesNotContain("operation_log", "trace_settings", "diag_command", "diag_maintenance", "FOR UPDATE"));
            assertThat(connection.getAutoCommit()).isTrue();
            assertThat(connection.isReadOnly()).isFalse();
            assertThat(connection.getTransactionIsolation()).isEqualTo(originalIsolation);
            assertThat(connection.getNetworkTimeout()).isEqualTo(originalNetworkTimeout);
            assertThat(waitSettings()).isEqualTo(originalWaitSettings);
        }

        private String waitSettings() throws SQLException {
            if (postgres) return jdbc.queryForObject("SELECT current_setting('statement_timeout') || ',' || "
                    + "current_setting('lock_timeout') || ',' || COALESCE(current_setting('transaction_timeout', true),'')", String.class);
            try (var statement = connection.createStatement()) {
                return jdbc.queryForObject("SELECT LOCK_TIMEOUT()", String.class) + "," + statement.getQueryTimeout();
            }
        }

        private UUID instance(Instant heartbeat, String state) {
            var run = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO diag_instance (run_id,instance_id,kind,computer,pid,build,protocol_version,
                        capabilities,registered_at,heartbeat_at,state,ended_at,queue_depth,dropped_events,
                        write_errors,snapshot_version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, run, "instance", "DEV", "host", 123, "before", 1, "INSTANCE_HEARTBEAT, SESSION_PRESENCE",
                    utc(heartbeat), utc(heartbeat), state, state.equals("STOPPED") ? utc(heartbeat) : null, 3, 1, 2, 1);
            return run;
        }

        private UUID session(UUID run, String user, String state, Instant changed, Instant published, String details) {
            var key = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO diag_session (session_key,run_id,user_id,running_count,operation_details,state,
                        state_changed_at,snapshot_version,published_at) VALUES (?,?,?,?,?,?,?,?,?)
                    """, key, run, user, 0, details, state, utc(changed), 1, utc(published));
            return key;
        }

        private Connection otherConnection() throws SQLException {
            var result = database.getConnection();
            result.setSchema(schema);
            return result;
        }

        @Override public void close() throws SQLException {
            try {
                connection.setSchema("public");
                try (var statement = connection.createStatement()) { statement.execute("DROP SCHEMA " + schema + " CASCADE"); }
            } finally { connection.close(); }
        }
    }

    private static OffsetDateTime utc(Instant time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }
}
