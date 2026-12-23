package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.api.MaintenancePolicyService.*;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TelemetryEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real journal and policy transaction on both databases, including lost COMMIT replies.
 * PostgreSQL requires an explicitly configured isolated DIAGNOSTICS_TEST_DATABASE_URL. */
class MaintenancePolicyServiceIT {
    enum Database { H2, POSTGRESQL }
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

    @ParameterizedTest @EnumSource(Database.class)
    void admissionReadsLatestPolicyWithoutAdminOrAuditAndFailsClosed(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            var allow = org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.ALLOW;
            var blocked = org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.BLOCKED;
            var unavailable = org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.UNAVAILABLE;
            assertThat(db.service.check(false).outcome()).isEqualTo(allow);
            db.jdbc.update("UPDATE diag_maintenance SET mode='LOGIN_BLOCKED', reason='Обновление БД'");
            assertThat(db.service.check(false).outcome()).isEqualTo(blocked);
            assertThat(db.service.check(false).reason()).isEqualTo("Обновление БД");
            assertThat(db.service.check(true).outcome()).isEqualTo(allow);
            db.jdbc.update("DELETE FROM diag_maintenance");
            assertThat(db.service.check(false).outcome()).isEqualTo(unavailable);
            assertThat(db.service.check(true).outcome()).isEqualTo(allow);
            assertThat(db.events()).isEmpty();
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void serverActorMetadataAndAtomicAuditVisibility(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("Первый администратор");
            var before = db.service.read();
            var actorSession = UUID.randomUUID();
            MaintenancePolicy blocked;
            try (var ignored = SessionKeys.bind(actorSession)) {
                blocked = db.service.change(before.version(), Mode.LOGIN_BLOCKED, "  Обновление 🧪  ");
            }
            assertThat(blocked.version()).isEqualTo(2);
            assertThat(blocked.changedBy()).isEqualTo("Первый администратор");
            assertThat(blocked.reason()).isEqualTo("Обновление 🧪");
            var audit = db.events().getFirst();
            assertThat(audit.get("event_type")).isEqualTo("SECURITY");
            assertThat(audit.get("user_id")).isEqualTo(blocked.changedBy());
            assertThat(audit.get("session_id")).isEqualTo(actorSession.toString());
            var payload = new ObjectMapper().readTree((String) audit.get("payload"));
            assertThat(payload.path("previousMode").asText()).isEqualTo("OPEN");
            assertThat(payload.path("mode").asText()).isEqualTo("LOGIN_BLOCKED");
            assertThat(payload.path("expectedVersion").asLong()).isEqualTo(1);
            assertThat(payload.path("version").asLong()).isEqualTo(2);
            assertThat(payload.path("actor").asText()).isEqualTo(blocked.changedBy());
            assertThat(payload.path("databaseTime").asText()).isEqualTo(blocked.changedAt().toString());
            assertThat(payload.path("requestId").asText()).isEqualTo(audit.get("trace_id"));
            assertThat(payload.path("reason").asText()).isEqualTo(blocked.reason());
            assertThat(payload.path("actorSessionKey").asText()).isEqualTo(actorSession.toString());

            // Observe through a different connection while both changes are still uncommitted.
            var observer = mock(EventSink.class);
            when(observer.acceptSecurityInCurrentTransaction(any())).thenAnswer(call -> {
                assertThat(db.base.sink.acceptSecurityInCurrentTransaction(call.getArgument(0))).isTrue();
                assertThat(db.peek()).isEqualTo(blocked);
                assertThat(db.events()).hasSize(1);
                return true;
            });
            admin("Второй администратор");
            var opened = db.service(db.source, observer).change(2, Mode.OPEN, "Работы завершены");
            assertThat(opened.version()).isEqualTo(3);
            assertThat(opened.changedBy()).isEqualTo("Второй администратор");
            assertThat(db.peek()).isEqualTo(opened);
            assertThat(db.events()).hasSize(2);
            assertThat(db.base.sink.getState().writtenEvents()).isEqualTo(2);
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void staleAdministratorCannotReopenOrOverwriteReason(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("admin-one");
            var blocked = db.service.change(1, Mode.LOGIN_BLOCKED, "ongoing work");
            admin("admin-two");
            assertThatThrownBy(() -> db.service.change(1, Mode.OPEN, "stale card"))
                    .isInstanceOfSatisfying(VersionConflictException.class, failure -> {
                        assertThat(failure.expectedVersion()).isEqualTo(1);
                        assertThat(failure.actualVersion()).isEqualTo(2);
                    });
            assertThat(db.peek()).isEqualTo(blocked);
            assertThat(db.events()).hasSize(1);
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void auditFailureRollsBackBothClosingAndOpening(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("admin");
            var open = db.peek();
            db.rejectAudit();
            assertThatThrownBy(() -> db.service.change(1, Mode.LOGIN_BLOCKED, "work"))
                    .isInstanceOf(AuditUnavailableException.class).hasCauseInstanceOf(DataAccessException.class);
            assertThat(db.peek()).isEqualTo(open);
            assertThat(db.events()).isEmpty();
            db.jdbc.execute("ALTER TABLE operation_log DROP CONSTRAINT reject_maintenance_audit");
            var blocked = db.service.change(1, Mode.LOGIN_BLOCKED, "work");
            db.rejectAudit();
            assertThatThrownBy(() -> db.service.change(2, Mode.OPEN, "done"))
                    .isInstanceOf(AuditUnavailableException.class);
            assertThat(db.peek()).isEqualTo(blocked);
            assertThat(db.events()).hasSize(1);
            assertThat(db.base.sink.getState().failedBatches()).isEqualTo(2);
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void noopUnknownClosedAndForeignDatasourceSinksCannotChangePolicy(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("admin");
            var before = db.peek();
            assertThatThrownBy(() -> db.service(db.source, NoopEventSink.INSTANCE).change(1, Mode.LOGIN_BLOCKED, "work"))
                    .isInstanceOf(AuditUnavailableException.class);
            var custom = mock(EventSink.class);
            assertThatThrownBy(() -> db.service(db.source, custom).change(1, Mode.LOGIN_BLOCKED, "work"))
                    .isInstanceOf(AuditUnavailableException.class);
            verify(custom, never()).acceptDurableConfirmed(any());
            verify(custom, never()).acceptDurable(any());
            verify(custom, never()).accept(any());
            var acquisitions = new AtomicInteger();
            var otherSource = new DelegatingDataSource(db.source) {
                @Override public Connection getConnection() throws SQLException {
                    acquisitions.incrementAndGet();
                    return super.getConnection();
                }
            };
            try (var otherSink = new AsyncEventSink(new JdbcTemplate(otherSource), new DataSourceTransactionManager(otherSource), 64)) {
                int initial = acquisitions.get();
                assertThatThrownBy(() -> db.service(db.source, otherSink).change(1, Mode.LOGIN_BLOCKED, "work"))
                        .isInstanceOf(AuditUnavailableException.class);
                assertThat(acquisitions.get()).isEqualTo(initial);
            }
            db.base.sink.close();
            assertThatThrownBy(() -> db.service.change(1, Mode.LOGIN_BLOCKED, "work"))
                    .isInstanceOf(AuditUnavailableException.class);
            assertThat(db.peek()).isEqualTo(before);
            assertThat(db.events()).isEmpty();
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void failedPolicyWriteAndMissingRowOrTableNeverProduceSuccessAudit(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("admin");
            var before = db.peek();
            db.jdbc.execute("ALTER TABLE diag_maintenance ADD CONSTRAINT reject_block CHECK(mode <> 'LOGIN_BLOCKED')");
            assertThatThrownBy(() -> db.service.change(1, Mode.LOGIN_BLOCKED, "work")).isInstanceOf(DataAccessException.class);
            assertThat(db.peek()).isEqualTo(before);
            db.jdbc.update("DELETE FROM diag_maintenance");
            assertThatThrownBy(db.service::read).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> db.service.change(1, Mode.OPEN, "done")).isInstanceOf(DataAccessException.class);
            db.jdbc.execute("DROP TABLE diag_maintenance");
            assertThatThrownBy(db.service::read).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> db.service.change(1, Mode.OPEN, "done")).isInstanceOf(DataAccessException.class);
            assertThat(db.events()).isEmpty();
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void concurrentAdministratorsHaveOneCommittedWinnerAndOneAudit(Database database) throws Exception {
        try (var db = new Fixture(database); var workers = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var results = new ArrayList<java.util.concurrent.Future<Object>>();
            for (String actor : List.of("admin-one", "admin-two")) results.add(workers.submit(() -> {
                try {
                    admin(actor);
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    try { return db.service.change(1, Mode.LOGIN_BLOCKED, actor); }
                    catch (VersionConflictException conflict) { return conflict; }
                } finally { SecurityContextHolder.clearContext(); }
            }));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var outcomes = List.of(results.get(0).get(5, TimeUnit.SECONDS), results.get(1).get(5, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(MaintenancePolicy.class::isInstance)).hasSize(1);
            assertThat(outcomes.stream().filter(VersionConflictException.class::isInstance)).hasSize(1);
            var winner = db.peek();
            assertThat(winner.version()).isEqualTo(2);
            assertThat(winner.changedBy()).isEqualTo(winner.reason());
            assertThat(db.events()).hasSize(1);
            assertThat(db.events().getFirst().get("user_id")).isEqualTo(winner.changedBy());
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void commitFailureIsUnknownWithoutReplayWhetherCommitReachedDatabaseOrNot(Database database) throws Exception {
        for (boolean afterCommit : new boolean[] {false, true}) try (var db = new Fixture(database)) {
            admin("admin");
            var faultCount = new AtomicInteger();
            var source = loseCommit(db.source, afterCommit, faultCount);
            try (var sink = new AsyncEventSink(new JdbcTemplate(source), new DataSourceTransactionManager(source), 64)) {
                var service = db.service(source, sink);
                assertThatThrownBy(() -> service.change(1, Mode.LOGIN_BLOCKED, "unknown commit"))
                        .isInstanceOfSatisfying(OutcomeUnknownException.class, unknown -> {
                            assertThat(faultCount.get()).isEqualTo(1);
                            assertThat(db.peek().version()).isEqualTo(afterCommit ? 2 : 1);
                            assertThat(db.events()).hasSize(afterCommit ? 1 : 0);
                            if (afterCommit) assertThat(db.events().getFirst().get("trace_id"))
                                    .isEqualTo(unknown.requestId().toString());
                        });
                assertThat(sink.getState().writtenEvents()).isZero();
                if (afterCommit) assertThatThrownBy(() -> service.change(1, Mode.OPEN, "blind retry"))
                        .isInstanceOf(VersionConflictException.class);
                assertThat(faultCount.get()).isEqualTo(1);
            }
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void oneConnectionPoolDoesNotNeedAnIndependentAuditTransaction(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("admin");
            var settings = new HikariConfig();
            settings.setDataSource(db.source); settings.setMaximumPoolSize(1); settings.setMinimumIdle(1);
            settings.setConnectionTimeout(300);
            try (var pool = new HikariDataSource(settings);
                 var sink = new AsyncEventSink(new JdbcTemplate(pool), new DataSourceTransactionManager(pool), 64)) {
                int networkTimeout;
                try (var connection = pool.getConnection()) { networkTimeout = connection.getNetworkTimeout(); }
                var saved = db.service(pool, sink).change(1, Mode.LOGIN_BLOCKED, "single connection");
                assertThat(db.peek()).isEqualTo(saved);
                assertThat(db.events()).hasSize(1);
                assertThat(sink.getState().writtenEvents()).isEqualTo(1);
                try (var connection = pool.getConnection()) {
                    assertThat(connection.getNetworkTimeout()).isEqualTo(networkTimeout);
                    assertThat(connection.getAutoCommit()).isTrue();
                }
            }
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void administrativeDecisionCommitsIndependentlyOfOuterReadOnlyTransaction(Database database) throws Exception {
        try (var db = new Fixture(database)) {
            admin("admin");
            var outer = new TransactionTemplate(new DataSourceTransactionManager(db.source));
            outer.setReadOnly(true);
            outer.executeWithoutResult(status -> {
                db.service.change(1, Mode.LOGIN_BLOCKED, "independent decision");
                assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
                status.setRollbackOnly();
            });
            assertThat(db.peek().mode()).isEqualTo(Mode.LOGIN_BLOCKED);
            assertThat(db.events()).hasSize(1);
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void lockFailureIsBoundedAndDoesNotProduceAudit(Database database) throws Exception {
        try (var db = new Fixture(database); var blocker = db.source.getConnection()) {
            admin("admin");
            var before = db.peek();
            blocker.setAutoCommit(false);
            try {
                try (var statement = blocker.createStatement()) { statement.executeUpdate("UPDATE diag_maintenance SET version=version"); }
                long started = System.nanoTime();
                assertThatThrownBy(() -> db.service.change(1, Mode.LOGIN_BLOCKED, "blocked writer"))
                        .isInstanceOf(DataAccessException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
            } finally { blocker.rollback(); }
            assertThat(db.peek()).isEqualTo(before);
            assertThat(db.events()).isEmpty();
        }
    }

    private static DataSource loseCommit(DataSource source, boolean afterCommit, AtomicInteger faults) {
        return new DelegatingDataSource(source) {
            @Override public Connection getConnection() throws SQLException {
                var connection = super.getConnection();
                var changed = new AtomicBoolean();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                                    && sql.startsWith("UPDATE diag_maintenance")) changed.set(true);
                            if (method.getName().equals("commit") && changed.get() && faults.compareAndSet(0, 1)) {
                                if (afterCommit) connection.commit();
                                throw new SQLException("Injected lost policy commit reply", "08006");
                            }
                            try { return method.invoke(connection, args); }
                            catch (InvocationTargetException failure) { throw failure.getCause(); }
                        });
            }
        };
    }

    private static void admin(String actor) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                actor, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    private static final class Fixture implements AutoCloseable {
        final FieldAuditTransactionsIT.Fixture base;
        final DataSource source;
        final JdbcTemplate jdbc;
        final MaintenancePolicyServiceImpl service;
        final Connection migrationConnection;
        Fixture(Database database) throws Exception {
            boolean postgres = database == Database.POSTGRESQL;
            if (postgres) assertThat(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"))
                    .as("An isolated real PostgreSQL database is required").startsWith("jdbc:postgresql://");
            base = new FieldAuditTransactionsIT.Fixture(true,
                    postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_URL") : "jdbc:h2:mem:maintenance_service_" + UUID.randomUUID()
                            + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                    postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_USER") : "sa",
                    postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD") : "");
            source = base.source; jdbc = base.jdbc;
            // Keep the H2 DDL session alive while CHECK expressions are used by other connections.
            migrationConnection = source.getConnection();
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-maintenance-"
                    + (postgres ? "postgresql" : "h2") + ".sql"))
                    .populate(migrationConnection);
            service = service(source, base.sink);
        }
        MaintenancePolicyServiceImpl service(DataSource source, EventSink sink) {
            return new MaintenancePolicyServiceImpl(new JdbcTemplate(source),
                    new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2), sink, true, 2, 500, 5);
        }
        MaintenancePolicy peek() {
            // An independent connection must not join the service's transaction in visibility tests.
            try (var connection = source.getConnection()) {
                return TelemetrySqlDialect.detect(connection).requireMaintenancePolicy().readRequired(connection, 2);
            } catch (SQLException failure) { throw new IllegalStateException(failure); }
        }
        List<Map<String,Object>> events() {
            // Also use an unbound template/source for visibility inside an audit callback.
            return new JdbcTemplate(new DelegatingDataSource(source)).queryForList(
                    "SELECT event_type,operation,user_id,session_id,trace_id,payload FROM operation_log "
                            + "WHERE operation='MaintenancePolicy.CHANGED' ORDER BY id");
        }
        void rejectAudit() {
            long lastId = jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM operation_log", Long.class);
            jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT reject_maintenance_audit "
                    + "CHECK(operation <> 'MaintenancePolicy.CHANGED' OR id <= " + lastId + ")");
        }
        @Override public void close() {
            try { base.close(); }
            finally {
                try { migrationConnection.close(); }
                catch (SQLException failure) { throw new IllegalStateException(failure); }
            }
        }
    }
}
