package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class SessionCommandAdmissionIT {
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }
    @Test void h2AdmissionAndSchema() throws Exception { try (var db = fixture(false)) { admission(db); schema(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL", matches="jdbc:postgresql://.*")
    void postgresqlAdmissionAndSchema() throws Exception { try (var db = fixture(true)) { admission(db); schema(db); } }
    @Test void h2Rejections() throws Exception { try (var db = fixture(false)) { rejections(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL", matches="jdbc:postgresql://.*")
    void postgresqlRejections() throws Exception { try (var db = fixture(true)) { rejections(db); } }
    @Test void h2ConcurrentAdmission() throws Exception { try (var db = fixture(false)) { concurrent(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL", matches="jdbc:postgresql://.*")
    void postgresqlConcurrentAdmission() throws Exception { try (var db = fixture(true)) { concurrent(db); } }
    @Test void h2CommitReplyLost() throws Exception { try (var db = fixture(false)) { uncertain(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL", matches="jdbc:postgresql://.*")
    void postgresqlCommitReplyLost() throws Exception { try (var db = fixture(true)) { uncertain(db); } }

    private void admission(Fixture db) throws Exception {
        authenticate(); var actorSession = UUID.randomUUID(); UUID id = UUID.randomUUID(); Command command;
        try (var ignored = SessionKeys.bind(actorSession)) {
            command = db.service.request(id, db.first, "  Причина 🧪  ");
            assertThat(command.state()).isEqualTo(State.PENDING);
            assertThat(command.expiresAt()).isEqualTo(command.createdAt().plusSeconds(180));
            assertThat(command.requestedBy()).isEqualTo("администратор");
            assertThat(command.requestedBySessionKey()).isEqualTo(actorSession);
            assertThat(command.reason()).isEqualTo("Причина 🧪");
            assertThat(db.service.find(id)).contains(command);
            assertThat(db.service.request(id, db.first, "Причина 🧪")).isEqualTo(command);
            var changedConfiguration = new SessionTerminationServiceImpl(db.jdbc, db.clock, true, Duration.ofMinutes(7), Duration.ofMinutes(10), 2, 500, 5, CommandAuditStub.INSTANCE);
            assertThat(changedConfiguration.request(id, db.first, "Причина 🧪")).isEqualTo(command);
            assertThatThrownBy(() -> db.service.request(id, db.first, "другая причина")).isInstanceOf(RequestConflictException.class);
        }
        assertThatThrownBy(() -> db.service.request(id, db.first, "Причина 🧪")).isInstanceOf(RequestConflictException.class);
        assertThatThrownBy(() -> db.service.request(UUID.randomUUID(), db.first, "повтор"))
                .isInstanceOfSatisfying(PendingCommandException.class, failure -> assertThat(failure.commandId()).isEqualTo(id));
        var second = new SessionTerminationServiceImpl(db.jdbc, db.clock, true, Duration.ofMinutes(7), Duration.ofMinutes(10), 2, 500, 5, CommandAuditStub.INSTANCE)
                .request(UUID.randomUUID(), db.second, "другой вход того же логина");
        assertThat(second.expiresAt()).isEqualTo(second.createdAt().plusSeconds(420));
        assertThat(second.target().sessionKey()).isNotEqualTo(command.target().sessionKey());
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isEqualTo(2);
        var before = db.jdbc.queryForList("SELECT * FROM diag_command ORDER BY command_id");
        db.migrate(); db.migrate();
        assertThat(db.jdbc.queryForList("SELECT * FROM diag_command ORDER BY command_id")).isEqualTo(before);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE state='ACTIVE'", Integer.class)).isEqualTo(2);
    }
    private void schema(Fixture db) {
        // A pending command stays exclusive after its deadline; only a later executor may confirm its outcome.
        var now = OffsetDateTime.now();
        db.jdbc.update("UPDATE diag_command SET created_at=?,expires_at=? WHERE target_session_key=?", now.minusMinutes(5), now.minusMinutes(2), db.first.sessionKey());
        assertThatThrownBy(() -> db.service.request(UUID.randomUUID(), db.first, "новый запрос" )).isInstanceOf(PendingCommandException.class);
        assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_command SET state='RECEIVED'" )).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_command SET state='DONE'" )).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_command SET expires_at=created_at" )).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_command SET reason=' '" )).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_command SET protocol_version=0" )).isInstanceOf(RuntimeException.class);
        db.jdbc.update("UPDATE diag_command SET state='DONE',completed_at=CURRENT_TIMESTAMP,result_code='NOT_FOUND'");
        db.service.request(UUID.randomUUID(), db.first, "новая команда после подтверждённого результата");
        db.jdbc.update("DELETE FROM diag_session"); db.jdbc.update("DELETE FROM diag_instance");
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isEqualTo(3);
    }
    private void rejections(Fixture db) {
        authenticate();
        for (Target wrong : List.of(new Target(UUID.randomUUID(), db.first.sessionKey(), "Иван🧪"),
                new Target(db.first.runId(), UUID.randomUUID(), "Иван🧪"), new Target(db.first.runId(), db.first.sessionKey(), "иван🧪")))
            assertThatThrownBy(() -> db.service.request(UUID.randomUUID(), wrong, "ошибка адреса")).isInstanceOf(TargetUnavailableException.class);
        for (String reason : List.of("", " ", "x".repeat(501)))
            assertThatThrownBy(() -> db.service.request(UUID.randomUUID(), db.first, reason)).isInstanceOf(IllegalArgumentException.class);
        db.jdbc.update("UPDATE diag_instance SET capabilities='SESSION_TRACE'"); reject(db, "UNSUPPORTED");
        db.jdbc.update("UPDATE diag_instance SET capabilities='SESSION_TERMINATION',protocol_version=99"); reject(db, "UNSUPPORTED");
        db.jdbc.update("UPDATE diag_instance SET protocol_version=1,heartbeat_at=?", OffsetDateTime.now().minusHours(1)); reject(db,"STALE");
        db.jdbc.update("UPDATE diag_instance SET heartbeat_at=CURRENT_TIMESTAMP");
        db.jdbc.update("UPDATE diag_session SET published_at=NULL"); reject(db,"STALE");
        db.jdbc.update("UPDATE diag_session SET published_at=CURRENT_TIMESTAMP,state='ENDED'"); reject(db,"NOT_ACTIVE");
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isZero();
    }
    private void reject(Fixture db, String code) {
        assertThatThrownBy(() -> db.service.request(UUID.randomUUID(), db.first, "проверка"))
                .isInstanceOfSatisfying(TargetUnavailableException.class, failure -> assertThat(failure.code()).isEqualTo(code));
    }
    private void concurrent(Fixture db) throws Exception {
        var gate = new CountDownLatch(1); var ids = new ArrayList<UUID>();
        try (var workers = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<java.util.concurrent.Future<UUID>>();
            for (int i=0;i<8;i++) {
                UUID id = UUID.randomUUID(); ids.add(id);
                futures.add(workers.submit(() -> {
                    authenticate(); gate.await();
                    try { return db.service.request(id, db.first, "гонка").commandId(); }
                    catch (PendingCommandException pending) { return pending.commandId(); }
                    finally { SecurityContextHolder.clearContext(); }
                }));
            }
            gate.countDown(); var results = new ArrayList<UUID>();
            for (var future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            assertThat(results.stream().distinct()).hasSize(1); assertThat(ids).contains(results.getFirst());
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command", Integer.class)).isEqualTo(1);
            authenticate(); Command saved = db.service.find(results.getFirst()).orElseThrow();
            // Same-ID retry through a second service instance also retains the original request/deadline.
            var another = new SessionTerminationServiceImpl(db.jdbc,db.clock,true,Duration.ofMinutes(3),Duration.ofMinutes(10),2,500,5, CommandAuditStub.INSTANCE);
            assertThat(another.request(saved.commandId(),db.first,"гонка")).isEqualTo(saved);
        }
    }
    private void uncertain(Fixture db) {
        authenticate(); var armed = new AtomicBoolean(true); var disconnected = new AtomicBoolean(false);
        var faulty = new DelegatingDataSource(db.source) {
            @Override public Connection getConnection() throws SQLException {
                if (disconnected.get()) throw new SQLException("Reply lost and connection unavailable", "08006");
                var connection = super.getConnection();
                var admission = new AtomicBoolean();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    try {
                        if (method.getName().equals("prepareStatement") && args[0] instanceof String sql && sql.startsWith("INSERT INTO diag_command")) admission.set(true);
                        Object result = method.invoke(connection, args);
                        if (method.getName().equals("commit") && admission.get() && armed.compareAndSet(true,false)) {
                            disconnected.set(true); throw new SQLException("Commit reply lost after commit", "08006");
                        }
                        return result;
                    } catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
            }
        };
        var service = new SessionTerminationServiceImpl(new JdbcTemplate(faulty), new DbClock(faulty,Duration.ofMinutes(1),Duration.ofSeconds(2),2),
                true,Duration.ofMinutes(3),Duration.ofMinutes(10),2,500,5, CommandAuditStub.INSTANCE);
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> service.request(id,db.first,"обрыв после commit"))
                .isInstanceOfSatisfying(OutcomeUnknownException.class, error -> assertThat(error.commandId()).isEqualTo(id));
        Command saved = db.service.find(id).orElseThrow(); disconnected.set(false);
        assertThat(service.request(id,db.first,"обрыв после commit")).isEqualTo(saved);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isEqualTo(1);
    }
    private static void authenticate() {
        var context = SecurityContextHolder.createEmptyContext(); context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "администратор",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))); SecurityContextHolder.setContext(context);
    }
    private static Fixture fixture(boolean postgres) throws Exception { return new Fixture(postgres); }
    private static final class Fixture implements AutoCloseable {
        final DriverManagerDataSource source; final JdbcTemplate jdbc; final Connection ddl;
        final String schema = "command_admission_" + UUID.randomUUID().toString().replace("-","");
        final boolean postgres; final DbClock clock; final SessionTerminationService service;
        final UUID run = UUID.randomUUID();
        final Target first = new Target(run,UUID.randomUUID(),"Иван🧪"), second = new Target(run,UUID.randomUUID(),"Иван🧪");
        Fixture(boolean postgres) throws Exception {
            this.postgres=postgres;
            source=postgres ? new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"))
                    : new DriverManagerDataSource("jdbc:h2:mem:commands_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
            jdbc=new JdbcTemplate(source); jdbc.execute("CREATE SCHEMA "+schema); source.setSchema(schema); ddl=source.getConnection();
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql")).populate(ddl); migrate();
            jdbc.update("""
                    INSERT INTO diag_instance(run_id,instance_id,kind,computer,pid,protocol_version,capabilities,registered_at,heartbeat_at,state,queue_depth,dropped_events,write_errors,snapshot_version)
                    VALUES (?,'admission','DEV','test',1,1,'SESSION_TERMINATION',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'UP',0,0,0,1)
                    """,run);
            for (Target target:List.of(first,second)) jdbc.update("""
                    INSERT INTO diag_session(session_key,run_id,user_id,running_count,state,state_changed_at,published_at,snapshot_version)
                    VALUES (?,?,?,0,'ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1)
                    """,target.sessionKey(),run,target.userId());
            clock=new DbClock(source,Duration.ofMinutes(1),Duration.ofSeconds(2),2);
            service=new SessionTerminationServiceImpl(jdbc,clock,true,Duration.ofMinutes(3),Duration.ofMinutes(10),2,500,5, CommandAuditStub.INSTANCE);
        }
        void migrate() throws Exception { new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-session-commands-"+(postgres?"postgresql":"h2")+".sql")).populate(ddl); }
        @Override public void close() throws Exception { try { jdbc.execute("DROP SCHEMA "+schema+" CASCADE"); } finally { ddl.close(); } }
    }
}
