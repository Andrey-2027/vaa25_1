package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.ipro.telemetry.core.DiagnosticRegistry.InstanceState.STOPPED;
import static org.ipro.telemetry.core.DiagnosticRegistry.InstanceState.UP;
import static org.ipro.telemetry.core.DiagnosticRegistry.SessionState.ACTIVE;
import static org.ipro.telemetry.core.DiagnosticRegistry.SessionState.ENDED;
import static org.ipro.telemetry.core.DiagnosticRegistry.SessionState.CLOSING;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.ipro.telemetry.api.TraceService.TraceWindow;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceState;
import org.ipro.telemetry.core.DiagnosticRegistry.SessionSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.SessionState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

class DiagnosticRegistryPersistenceIT {

    private static final int TIMEOUT = 5;
    private static final UUID FIRST_RUN = new UUID(0, 1);
    private static final UUID SECOND_RUN = new UUID(0, 2);
    private static final UUID SESSION = new UUID(0, 3);

    @Test
    void h2Registry() throws Exception {
        verify(new DriverManagerDataSource("jdbc:h2:mem:registry_" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE",
                "sa", ""));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlRegistry() throws Exception {
        verify(new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")));
    }

    private void verify(DriverManagerDataSource source) throws Exception {
        String schema = "registry_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                var ddl = new FileSystemResource("scripts/telemetry-registry-postgresql.sql");
                ScriptUtils.executeSqlScript(connection, ddl);
                var clock = new DbClock(new JdbcTemplate(source));
                var dialect = clock.dialect(connection);
                var registry = dialect.requireRegistry();
                var now = dialect.clock().read(statement);
                assertThat(now).isBetween(Instant.now().minusSeconds(30), Instant.now().plusSeconds(30));
                assertThat(registry.publishInstance(connection, TIMEOUT, instance(FIRST_RUN, UP, 1), now)).isTrue();
                verifyUpgrade(connection, registry, ddl, now);
                verifyUnknownBatchCounts(connection, registry, now);
                verifyPublications(connection, registry, now);
                verifyWindows(connection, registry, now);
                verifyConcurrentInsert(source, schema, connection, registry, now);
                verifyCleanup(connection, registry, now);
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private void verifyUpgrade(Connection connection, DiagnosticRegistry registry, FileSystemResource ddl, Instant now)
            throws SQLException {
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, ACTIVE, 1, now), now)).isTrue();
        try (var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE diag_instance DROP COLUMN running_count");
            statement.execute("ALTER TABLE diag_instance DROP COLUMN operation_details");
            statement.execute("ALTER TABLE diag_session DROP COLUMN published_at");
            statement.execute("ALTER TABLE diag_session ALTER COLUMN login_at SET NOT NULL");
        }
        ScriptUtils.executeSqlScript(connection, ddl);
        ScriptUtils.executeSqlScript(connection, ddl);
        var instance = registry.readInstances(connection, TIMEOUT, 0, 10).getFirst();
        assertThat(instance.snapshot()).isEqualTo(instance(FIRST_RUN, UP, 1));
        var session = registry.readSessions(connection, TIMEOUT, FIRST_RUN, 0, 10).getFirst();
        assertThat(session.snapshot()).isEqualTo(session(FIRST_RUN, ACTIVE, 1, now));
        assertThat(session.publishedAt()).isNull();
    }

    private void verifyUnknownBatchCounts(Connection connection, DiagnosticRegistry registry, Instant now) throws Exception {
        UUID key = new UUID(0, 90);
        var inserts = new AtomicInteger();
        Connection unknown = batchCounts(connection, Statement.SUCCESS_NO_INFO, inserts);
        connection.setAutoCommit(false);
        try {
            lockOwner(connection);
            registry.publishActiveSessions(unknown, TIMEOUT, List.of(batchSession(key, ACTIVE, 1)), now);
            connection.commit();
            var inserted = batchRow(connection, registry, key);
            assertThat(inserted.loginAt()).isNull();
            assertThat(inserted.operationDetails()).contains("\"action\":true");

            lockOwner(connection);
            registry.publishActiveSessions(unknown, TIMEOUT, List.of(batchSession(key, ACTIVE, 2)), now.plusSeconds(1));
            connection.commit();
            assertThat(batchRow(connection, registry, key).version()).isEqualTo(2);

            lockOwner(connection);
            Connection failed = batchCounts(connection, Statement.EXECUTE_FAILED, new AtomicInteger());
            assertThatThrownBy(() -> registry.publishActiveSessions(failed, TIMEOUT,
                    List.of(batchSession(key, ACTIVE, 3)), now.plusSeconds(2)))
                    .isInstanceOf(SQLException.class).hasMessageContaining("batch failed");
            connection.rollback();
            assertThat(batchRow(connection, registry, key).version()).isEqualTo(2);

            assertThat(registry.publishSession(connection, TIMEOUT, batchSession(key, ENDED, 3), now.plusSeconds(3))).isTrue();
            connection.commit();
            lockOwner(connection);
            registry.publishActiveSessions(unknown, TIMEOUT, List.of(batchSession(key, ACTIVE, 4)), now.plusSeconds(4));
            connection.commit();
            assertThat(batchRow(connection, registry, key).state()).isEqualTo(ENDED);
            assertThat(batchRow(connection, registry, key).version()).isEqualTo(3);
            assertThat(inserts).hasValue(3);
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
            try (var delete = connection.prepareStatement("DELETE FROM diag_session WHERE session_key = ?")) {
                delete.setObject(1, key);
                delete.executeUpdate();
            }
        }
    }

    private static SessionSnapshot batchSession(UUID key, SessionState state, long version) {
        return new SessionSnapshot(key, FIRST_RUN, "alice", null, null, null, null, 0,
                "{\"schemaVersion\":2,\"observed\":{\"action\":true,\"browser\":false}}",
                null, null, state, state == ENDED ? "SESSION_CLOSED" : null, version);
    }

    private static SessionSnapshot batchRow(Connection connection, DiagnosticRegistry registry, UUID key) throws SQLException {
        return registry.readSessions(connection, TIMEOUT, FIRST_RUN, 0, 100).stream()
                .map(DiagnosticRegistry.SessionRow::snapshot).filter(row -> row.sessionKey().equals(key))
                .findFirst().orElseThrow();
    }

    private static void lockOwner(Connection connection) throws SQLException {
        try (var lock = connection.prepareStatement("SELECT run_id FROM diag_instance WHERE run_id = ? FOR UPDATE")) {
            lock.setObject(1, FIRST_RUN);
            try (var result = lock.executeQuery()) { assertThat(result.next()).isTrue(); }
        }
    }

    private static Connection batchCounts(Connection original, int forcedCount, AtomicInteger inserts) {
        return (Connection) Proxy.newProxyInstance(DiagnosticRegistryPersistenceIT.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    Object answer = invoke(method, original, args);
                    if (method.getName().equals("prepareStatement") && args[0] instanceof String sql) {
                        if (sql.startsWith("INSERT INTO diag_session")) inserts.incrementAndGet();
                        if (sql.startsWith("UPDATE diag_session")) {
                            var statement = (PreparedStatement) answer;
                            return Proxy.newProxyInstance(DiagnosticRegistryPersistenceIT.class.getClassLoader(),
                                    new Class<?>[] {PreparedStatement.class}, (ignored, call, values) -> {
                                        Object value = invoke(call, statement, values);
                                        if (call.getName().equals("executeBatch")) java.util.Arrays.fill((int[]) value, forcedCount);
                                        return value;
                                    });
                        }
                    }
                    return answer;
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }

    private void verifyPublications(Connection connection, DiagnosticRegistry registry, Instant now)
            throws SQLException {
        var later = now.plusSeconds(2);
        assertThat(registry.publishSession(connection, TIMEOUT, session(SECOND_RUN, ACTIVE, 1, now), now)).isFalse();
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, CLOSING, 2, now), later)).isTrue();
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, ACTIVE, 3, now), later)).isFalse();
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, CLOSING, 4, now),
                later.plusSeconds(1))).isTrue();
        var revoked = registry.readSessions(connection, TIMEOUT, FIRST_RUN, 0, 1).getFirst();
        assertThat(revoked.stateChangedAt()).isEqualTo(later);
        assertThat(revoked.publishedAt()).isEqualTo(later.plusSeconds(1));
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, ENDED, 5, now),
                later.plusSeconds(2))).isTrue();
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, ACTIVE, 6, now), later)).isFalse();
        var ended = registry.readSessions(connection, TIMEOUT, FIRST_RUN, 0, 1).getFirst();
        assertThat(ended.snapshot()).isEqualTo(session(FIRST_RUN, ENDED, 5, now));
        assertThat(ended.stateChangedAt()).isEqualTo(later.plusSeconds(2));
        assertThat(ended.publishedAt()).isEqualTo(later.plusSeconds(2));
        var shutdown = later.plusSeconds(3);
        assertThat(registry.publishInstance(connection, TIMEOUT, instance(FIRST_RUN, STOPPED, 2), shutdown)).isTrue();
        registry.endOwnedSessions(connection, TIMEOUT, FIRST_RUN, shutdown);
        assertThat(registry.publishInstance(connection, TIMEOUT, instance(FIRST_RUN, UP, 3), shutdown)).isFalse();
        assertThat(registry.publishInstance(connection, TIMEOUT, instance(FIRST_RUN, STOPPED, 2), shutdown)).isFalse();
        assertThat(registry.publishSession(connection, TIMEOUT, session(FIRST_RUN, ACTIVE, 7, now), shutdown)).isFalse();
        assertThat(registry.readSessions(connection, TIMEOUT, FIRST_RUN, 0, 1)).containsExactly(ended);
        var stopped = registry.readInstances(connection, TIMEOUT, 0, 1).getFirst();
        assertThat(stopped.snapshot()).isEqualTo(instance(FIRST_RUN, STOPPED, 2));
        assertThat(stopped.registeredAt()).isEqualTo(now);
        assertThat(stopped.heartbeatAt()).isEqualTo(shutdown);
        assertThat(stopped.endedAt()).isEqualTo(shutdown);
    }

    private void verifyWindows(Connection connection, DiagnosticRegistry registry, Instant now) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE trace_settings (user_id varchar(64), trace_until timestamp with time zone)");
        }
        try (var statement = connection.prepareStatement("INSERT INTO trace_settings VALUES (?, ?)")) {
            var users = new String[] {"alice", "alice", "*", "expired"};
            var times = new long[] {30, 60, 45, 0};
            for (int index = 0; index < users.length; index++) {
                statement.setString(1, users[index]);
                statement.setObject(2, OffsetDateTime.ofInstant(now.plusSeconds(times[index]), ZoneOffset.UTC));
                statement.executeUpdate();
            }
        }
        assertThat(registry.readTraceWindows(connection, TIMEOUT, now)).containsExactlyInAnyOrder(
                new TraceWindow("alice", now.plusSeconds(30)), new TraceWindow("*", now.plusSeconds(45)));
    }

    private void verifyConcurrentInsert(DriverManagerDataSource source, String schema, Connection connection,
                                        DiagnosticRegistry registry, Instant now) throws Exception {
        connection.setAutoCommit(false);
        try (var executor = Executors.newSingleThreadExecutor()) {
            assertThat(registry.publishInstance(connection, TIMEOUT, instance(SECOND_RUN, UP, 1), now)).isTrue();
            var submitting = new CountDownLatch(1);
            var published = executor.submit(() -> {
                try (var other = source.getConnection()) {
                    other.setSchema(schema);
                    other.setAutoCommit(false);
                    submitting.countDown();
                    var applied = registry.publishInstance(other, TIMEOUT, instance(SECOND_RUN, UP, 2), now);
                    other.commit();
                    return applied;
                }
            });
            try {
                assertThat(submitting.await(TIMEOUT, TimeUnit.SECONDS)).isTrue();
            } finally {
                connection.commit();
            }
            assertThat(published.get(TIMEOUT, TimeUnit.SECONDS)).isTrue();
        } finally {
            connection.setAutoCommit(true);
        }

        var second = registry.readInstances(connection, TIMEOUT, 1, 1);
        assertThat(second).singleElement().satisfies(row -> {
            assertThat(row.snapshot()).isEqualTo(instance(SECOND_RUN, UP, 2));
            assertThat(row.registeredAt()).isEqualTo(now);
        });
        assertThat(registry.publishInstance(connection, TIMEOUT, instance(SECOND_RUN, UP, 1),
                now.plusSeconds(10))).isFalse();
        assertThat(registry.readInstances(connection, TIMEOUT, 1, 1).getFirst().heartbeatAt()).isEqualTo(now);
        assertThat(registry.publishSession(connection, TIMEOUT, session(SECOND_RUN, ENDED, 7, now), now)).isFalse();
    }

    private void verifyCleanup(Connection connection, DiagnosticRegistry registry, Instant now) throws SQLException {
        var cutoff = now.plusSeconds(10);
        assertThat(registry.deleteExpiredSessions(connection, TIMEOUT, now, 1)).isZero();
        assertThat(registry.deleteExpiredEmptyInstances(connection, TIMEOUT, cutoff, 10)).isOne();
        assertThat(registry.readInstances(connection, TIMEOUT, 0, 10)).singleElement()
                .satisfies(row -> assertThat(row.snapshot().runId()).isEqualTo(FIRST_RUN));
        assertThat(registry.deleteExpiredSessions(connection, TIMEOUT, cutoff, 1)).isOne();
        assertThat(registry.deleteExpiredEmptyInstances(connection, TIMEOUT, cutoff, 1)).isOne();
        assertThat(registry.readInstances(connection, TIMEOUT, 0, 10)).isEmpty();
    }

    private InstanceSnapshot instance(UUID runId, InstanceState state, long version) {
        return new InstanceSnapshot(runId, "Тестовая JVM", TelemetryRunIdentity.Kind.DEV, "host", 123L, null, null,
                1, "REGISTRY", state, 1, 2L, 3L, 4L, version, null, null);
    }

    private SessionSnapshot session(UUID runId, SessionState state, long version, Instant login) {
        return new SessionSnapshot(SESSION, runId, "Пользователь", login, login, null, "Форма", 0,
                null, null, null, state, state == ENDED ? "LOGOUT" : null, version);
    }
}
