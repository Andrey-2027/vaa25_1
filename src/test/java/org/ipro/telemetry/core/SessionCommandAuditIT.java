package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.ipro.telemetry.api.SessionTerminationService.RESULT_AUDIT_UNCONFIRMED;
import static org.mockito.Mockito.*;
import java.lang.reflect.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import com.zaxxer.hikari.*;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class SessionCommandAuditIT {
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }
    @ParameterizedTest @ValueSource(strings={"happy","requestFailure","resultFailure","requestCommit","resultCommit","markerCommit","terminalStates","admissionCommit","oneConnection","targetChanged"})
    void h2(String scenario) throws Exception { try (var db = new Fixture(false)) { verify(db, scenario); } }
    @ParameterizedTest @ValueSource(strings={"happy","requestFailure","resultFailure","requestCommit","resultCommit","markerCommit","terminalStates","admissionCommit","oneConnection","targetChanged"})
    @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresql(String scenario) throws Exception { try (var db = new Fixture(true)) { verify(db, scenario); } }
    private void verify(Fixture db, String scenario) throws Exception {
        authenticate();
        switch (scenario) {
            case "happy" -> happy(db); case "requestFailure" -> requestFailure(db); case "resultFailure" -> resultFailure(db);
            case "requestCommit" -> lostAuditCommit(db, 1); case "resultCommit" -> lostAuditCommit(db, 2);
            case "markerCommit" -> markerCommit(db); case "terminalStates" -> terminalStates(db);
            case "admissionCommit" -> admissionCommit(db); case "oneConnection" -> oneConnection(db);
            case "targetChanged" -> targetChanged(db);
            default -> throw new AssertionError(scenario);
        }
    }
    private void happy(Fixture db) throws Exception {
        UUID actorSession = UUID.randomUUID(); Command command;
        try (var bound = SessionKeys.bind(actorSession)) { command = db.request(); assertThat(db.service.request(command.commandId(), db.target, "Завершить выбранный вход 🧪")).isEqualTo(command); }
        SecurityContextHolder.clearContext(); db.executor.executeCycle();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull(); authenticate();
        var saved = db.read(command); assertThat(saved.state()).isEqualTo(State.DONE); assertThat(saved.resultMessage()).isNull();
        var events = db.events(command); assertThat(events).hasSize(2);
        assertThat(events).allSatisfy(event -> {
            assertThat(event.get("user_id")).isEqualTo("оператор"); assertThat(event.get("session_id")).isEqualTo(db.target.sessionKey().toString());
            assertThat(event.get("payload").toString()).contains(actorSession.toString(), db.run.toString(), "Завершить выбранный вход 🧪", "confirmsPhysicalClosure\":false");
        });
        var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(events.getLast().get("payload").toString());
        assertThat(Instant.parse(payload.path("completedAt").asText())).isEqualTo(saved.completedAt());
        assertThat(Instant.parse(payload.path("appliedAt").asText())).isEqualTo(saved.appliedAt());
        db.executor.executeCycle(); assertThat(db.events(command)).hasSize(2); assertThat(db.presence.unconfirmedTerminations()).isEmpty();
    }
    private void requestFailure(Fixture db) {
        db.jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT reject_audit CHECK(operation <> 'SessionTermination.REQUESTED')");
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> db.service.request(id, db.target, "reason")).isInstanceOfSatisfying(AuditUnavailableException.class, error -> assertThat(error.commandId()).isEqualTo(id));
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isZero(); assertThat(db.presence.admit(db.target.sessionKey())).isTrue();
        assertThat(db.base.sink.getState().failedBatches()).isEqualTo(1);
        db.jdbc.execute("ALTER TABLE operation_log DROP CONSTRAINT reject_audit");
        var command = db.service.request(id, db.target, "reason"); db.executor.executeCycle(); assertThat(db.read(command).state()).isEqualTo(State.DONE);
        // A no-op or unconfirmed third-party sink must not admit another command.
        var noJournal = db.service(db.source, NoopEventSink.INSTANCE, Duration.ofMinutes(3));
        assertThatThrownBy(() -> noJournal.request(UUID.randomUUID(), db.other, "reason")).isInstanceOf(AuditUnavailableException.class);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isEqualTo(1);
    }
    private void resultFailure(Fixture db) throws Exception {
        db.jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT reject_audit CHECK(operation <> 'SessionTermination.RESULT')");
        var shortService = db.service(db.source, db.base.sink, Duration.ofSeconds(2));
        var command = shortService.request(UUID.randomUUID(), db.target, "result failure");
        assertThatThrownBy(db.executor::executeCycle).isInstanceOf(AuditUnavailableException.class);
        assertThat(db.read(command).state()).isEqualTo(State.DONE); assertThat(db.read(command).resultMessage()).isEqualTo(RESULT_AUDIT_UNCONFIRMED);
        assertThat(db.presence.admit(db.target.sessionKey())).isFalse(); assertThat(db.presence.admit(db.other.sessionKey())).isTrue();
        db.presence.logout(db.target.sessionKey()); db.jdbc.update("UPDATE diag_session SET state='ENDED' WHERE session_key=?", db.target.sessionKey());
        while (Instant.now().isBefore(command.expiresAt())) Thread.sleep(25);
        assertThat(db.presence.unconfirmedTerminations()).hasSize(1); assertThat(db.base.sink.getState().failedBatches()).isPositive();
        db.jdbc.execute("ALTER TABLE operation_log DROP CONSTRAINT reject_audit");
        SecurityContextHolder.clearContext(); db.executor.executeCycle(); authenticate();
        assertThat(db.read(command).resultMessage()).isNull(); assertThat(db.read(command).state()).isEqualTo(State.DONE);
        assertThat(db.jdbc.queryForObject("SELECT state FROM diag_session WHERE session_key=?", String.class, db.target.sessionKey())).isEqualTo("ENDED");
        assertThat(db.events(command)).hasSize(2); assertThat(db.presence.unconfirmedTerminations()).isEmpty();
    }
    private void lostAuditCommit(Fixture db, int event) throws Exception {
        var source = loseCommit(db.source, "INSERT INTO operation_log", event, null);
        try (var sink = new AsyncEventSink(new JdbcTemplate(source), new DataSourceTransactionManager(source), 64)) {
            var service = db.service(db.source, sink, Duration.ofMinutes(3)); UUID id = UUID.randomUUID(); Command command;
            if (event == 1) {
                assertThatThrownBy(() -> service.request(id, db.target, "unknown audit commit")).isInstanceOf(AuditUnavailableException.class);
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isZero();
            }
            command = service.request(id, db.target, "unknown audit commit");
            var executor = db.executor(db.source, sink);
            try {
                if (event == 2) { assertThatThrownBy(executor::executeCycle).isInstanceOf(AuditUnavailableException.class); assertThat(db.read(command).resultMessage()).isEqualTo(RESULT_AUDIT_UNCONFIRMED); }
                executor.executeCycle(); assertThat(db.read(command).state()).isEqualTo(State.DONE); assertThat(db.read(command).resultMessage()).isNull();
                assertThat(db.events(command)).hasSize(3); // Append-only journal: same command ID may be delivered twice after an unknown audit commit.
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isEqualTo(1); assertThat(sink.getState().failedBatches()).isEqualTo(1);
            } finally { executor.destroy(); }
        }
    }
    private void markerCommit(Fixture db) {
        var command = db.request(); var executor = db.executor(loseCommit(db.source, "UPDATE diag_command SET result_message=NULL", 1, null), db.base.sink);
        try {
            assertThatThrownBy(executor::executeCycle).isInstanceOf(RuntimeException.class);
            assertThat(db.read(command).resultMessage()).isNull(); assertThat(db.presence.unconfirmedTerminations()).hasSize(1);
            executor.executeCycle(); assertThat(db.events(command)).hasSize(2); assertThat(db.presence.unconfirmedTerminations()).isEmpty();
        } finally { executor.destroy(); }
    }
    private void terminalStates(Fixture db) {
        var unsupported = db.request(); db.jdbc.update("UPDATE diag_command SET protocol_version=99 WHERE command_id=?", unsupported.commandId()); db.executor.executeCycle();
        assertThat(db.read(unsupported).state()).isEqualTo(State.UNSUPPORTED);
        var expired = db.request(); db.jdbc.update("UPDATE diag_command SET created_at=?,expires_at=? WHERE command_id=?", OffsetDateTime.now().minusMinutes(5), OffsetDateTime.now().minusMinutes(1), expired.commandId()); db.executor.executeCycle();
        assertThat(db.read(expired).state()).isEqualTo(State.EXPIRED);
        var failed = db.request(); db.jdbc.update("UPDATE diag_command SET target_user_id='Alice' WHERE command_id=?", failed.commandId()); db.executor.executeCycle();
        assertThat(db.read(failed).state()).isEqualTo(State.FAILED); assertThat(db.presence.admit(db.target.sessionKey())).isTrue();
        var missing = db.request(); db.presence.logout(db.target.sessionKey()); db.executor.executeCycle(); assertThat(db.read(missing).resultCode()).isEqualTo("NOT_FOUND");
        for (var command : List.of(unsupported, expired, failed, missing)) { assertThat(db.read(command).resultMessage()).isNull(); assertThat(db.events(command)).hasSize(2); }
    }
    private void admissionCommit(Fixture db) {
        var offline = new AtomicBoolean(); var source = loseCommit(db.source, "INSERT INTO diag_command", 1, offline);
        var service = db.service(source, db.base.sink, Duration.ofMinutes(3)); UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> service.request(id, db.target, "lost admission")).isInstanceOf(OutcomeUnknownException.class);
        offline.set(false); var saved = service.request(id, db.target, "lost admission"); db.executor.executeCycle();
        assertThat(db.events(saved)).hasSize(2); assertThat(db.events(saved)).noneSatisfy(event -> assertThat(event.get("operation")).isEqualTo("SessionTermination.REJECTED"));
    }
    private void oneConnection(Fixture db) throws Exception {
        var config = new HikariConfig(); config.setDataSource(db.source); config.setMaximumPoolSize(1); config.setMinimumIdle(1); config.setConnectionTimeout(300);
        try (var pool = new HikariDataSource(config); var sink = new AsyncEventSink(new JdbcTemplate(pool), new DataSourceTransactionManager(pool), 64)) {
            var confirmed = mock(EventSink.class);
            when(confirmed.acceptDurableConfirmed(any())).thenAnswer(call -> { assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse(); return sink.acceptDurableConfirmed(call.getArgument(0)); });
            var service = db.service(pool, confirmed, Duration.ofMinutes(3)); var executor = db.executor(pool, confirmed);
            try { var command = service.request(UUID.randomUUID(), db.target, "one connection"); executor.executeCycle(); assertThat(db.read(command).resultMessage()).isNull(); assertThat(db.events(command)).hasSize(2); }
            finally { executor.destroy(); }
        }
    }
    private void targetChanged(Fixture db) {
        var sink = mock(EventSink.class);
        when(sink.acceptDurableConfirmed(any())).thenAnswer(call -> {
            org.ipro.telemetry.api.TelemetryEvent event = call.getArgument(0);
            boolean saved = db.base.sink.acceptDurableConfirmed(event);
            if (event.operation().equals("SessionTermination.REQUESTED")) db.jdbc.update("UPDATE diag_instance SET capabilities=''");
            return saved;
        });
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> db.service(db.source, sink, Duration.ofMinutes(3)).request(id, db.target, "changed during audit"))
                .isInstanceOf(TargetUnavailableException.class);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isZero();
        assertThat(db.jdbc.queryForList("SELECT operation FROM operation_log WHERE trace_id=? ORDER BY id", String.class, id.toString()))
                .containsExactly("SessionTermination.REQUESTED", "SessionTermination.REJECTED");
        assertThat(db.jdbc.queryForObject("SELECT payload FROM operation_log WHERE operation='SessionTermination.REJECTED'", String.class)).contains("UNSUPPORTED");
    }
    private static DataSource loseCommit(DataSource source, String sqlPrefix, int eventNumber, AtomicBoolean offline) {
        var commits = new AtomicInteger();
        return new DelegatingDataSource(source) { @Override public Connection getConnection() throws SQLException {
            if (offline != null && offline.get()) throw new SQLException("Connection unavailable after commit", "08006");
            var connection = super.getConnection(); var selected = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                try {
                    if (method.getName().equals("prepareStatement") && args[0] instanceof String sql && sql.startsWith(sqlPrefix)) selected.set(true);
                    Object value = method.invoke(connection, args);
                    if (method.getName().equals("commit") && selected.get() && commits.incrementAndGet() == eventNumber) { if (offline != null) offline.set(true); throw new SQLException("Commit reply lost after commit", "08006"); }
                    return value;
                } catch (InvocationTargetException error) { throw error.getCause(); }
            });
        }};
    }
    private static void authenticate() { var context = SecurityContextHolder.createEmptyContext(); context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("оператор", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))); SecurityContextHolder.setContext(context); }
    private static final class Fixture implements AutoCloseable {
        final FieldAuditTransactionsIT.Fixture base; final DriverManagerDataSource source; final JdbcTemplate jdbc; final Connection ddl;
        final TelemetryRunIdentity identity = new TelemetryRunIdentity("audit-owner", TelemetryRunIdentity.Kind.DEV, "test");
        final UUID run = UUID.fromString(identity.origin().runId()); final Target target = new Target(run, UUID.randomUUID(), "alice"), other = new Target(run, UUID.randomUUID(), "alice");
        final LocalPresenceRegistry presence; final DbClock clock; final SessionTerminationServiceImpl service; final SessionCommandExecutor executor;
        Fixture(boolean postgres) throws Exception {
            base = new FieldAuditTransactionsIT.Fixture(true, postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_URL") : "jdbc:h2:mem:command_audit_" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_USER") : "sa", postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD") : "");
            source = base.source; jdbc = base.jdbc; ddl = source.getConnection();
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"), new FileSystemResource("scripts/telemetry-session-commands-" + (postgres ? "postgresql" : "h2") + ".sql")).populate(ddl);
            jdbc.update("INSERT INTO diag_instance(run_id,instance_id,kind,computer,pid,protocol_version,capabilities,registered_at,heartbeat_at,state,queue_depth,dropped_events,write_errors,snapshot_version) VALUES (?,'test','DEV','test',1,1,'SESSION_TERMINATION',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'UP',0,0,0,1)", run);
            for (var address : List.of(target, other)) jdbc.update("INSERT INTO diag_session(session_key,run_id,user_id,running_count,state,state_changed_at,published_at,snapshot_version) VALUES(?,?,?,0,'ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1)", address.sessionKey(), run, address.userId());
            clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2); presence = new LocalPresenceRegistry(clock);
            presence.login(target.sessionKey(), "alice", () -> true); presence.login(other.sessionKey(), "alice", () -> true);
            service = service(source, base.sink, Duration.ofMinutes(3)); executor = executor(source, base.sink);
        }
        SessionTerminationServiceImpl service(DataSource source, EventSink sink, Duration ttl) { return new SessionTerminationServiceImpl(new JdbcTemplate(source), new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2), true, ttl, Duration.ofMinutes(10), 2, 500, 5, sink); }
        SessionCommandExecutor executor(DataSource source, EventSink sink) { return new SessionCommandExecutor(source, clock, presence, identity, Duration.ofDays(1), 32, 256, 2, 500, 5, sink); }
        Command request() { return service.request(UUID.randomUUID(), target, "Завершить выбранный вход 🧪"); }
        Command read(Command command) { return service.find(command.commandId()).orElseThrow(); }
        List<Map<String,Object>> events(Command command) { return jdbc.queryForList("SELECT operation,user_id,session_id,payload FROM operation_log WHERE trace_id=? ORDER BY id", command.commandId().toString()); }
        @Override public void close() throws Exception { try { executor.destroy(); ddl.close(); } finally { base.close(); } }
    }
}
