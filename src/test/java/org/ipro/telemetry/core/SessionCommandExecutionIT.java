package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.transaction.support.TransactionTemplate;

class SessionCommandExecutionIT {
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }
    @ParameterizedTest @ValueSource(strings={"selected","expiry","recovery","commit","migration","saving","inspect","empty","stopAck","stopAudit"})
    void h2(String scenario) throws Exception { try(var db=new Fixture(false)){verify(db,scenario);} }
    @ParameterizedTest @ValueSource(strings={"selected","expiry","recovery","commit","migration","saving","inspect","empty","stopAck","stopAudit"})
    @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresql(String scenario) throws Exception { try(var db=new Fixture(true)){verify(db,scenario);} }
    private void verify(Fixture db,String scenario) throws Exception {
        authenticate();
        switch(scenario){case "selected"->selected(db);case "expiry"->expiry(db);case "recovery"->recovery(db);case "commit"->commit(db);case "migration"->migration(db);case "saving"->saving(db);case "inspect"->inspect(db);case "empty"->empty(db);case "stopAck"->stopConfirmation(db,false);case "stopAudit"->stopConfirmation(db,true);default->throw new AssertionError(scenario);}
    }
    private void empty(Fixture db) {
        var connections = new java.util.concurrent.atomic.AtomicInteger();
        var source = new DelegatingDataSource(db.source) {
            @Override public Connection getConnection() throws SQLException { connections.incrementAndGet(); return super.getConnection(); }
        };
        var clock = org.mockito.Mockito.spy(db.clock);
        try (var wrapped = new ExecutorCloser(new SessionCommandExecutor(source, clock, db.presence, db.identity,
                Duration.ofSeconds(15), 32, 256, 2, 500, 5, CommandAuditStub.INSTANCE))) {
            wrapped.value.executeCycle();
            assertThat(connections.get()).isEqualTo(1);
            org.mockito.Mockito.verify(clock, org.mockito.Mockito.never()).refresh();
        }
    }

    private void stopConfirmation(Fixture db, boolean audit) throws Exception {
        var first = db.request(db.first); db.request(db.second);
        var entered = new CountDownLatch(1); var released = new CountDownLatch(1);
        var intercept = new AtomicBoolean(true);
        var source = new DelegatingDataSource(db.source) {
            @Override public Connection getConnection() throws SQLException {
                var target = super.getConnection();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                            && sql.startsWith(audit ? "UPDATE diag_command SET result_message=NULL" : "UPDATE diag_command SET state=")
                            && intercept.compareAndSet(true, false)) {
                        entered.countDown();
                        try { if (!released.await(5, TimeUnit.SECONDS)) throw new SQLException("Confirmation not released"); }
                        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new SQLException("Stopped during confirmation", "57014", stopped); }
                    }
                    try { return method.invoke(target, args); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
            }
        };
        var executor = new SessionCommandExecutor(source, db.clock, db.presence, db.identity,
                Duration.ofMillis(10), 1, 1, 2, 500, 5, CommandAuditStub.INSTANCE);
        try {
            executor.start(); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime(); executor.stop(); executor.destroy();
            var cycling = (AtomicBoolean) org.springframework.test.util.ReflectionTestUtils.getField(executor, "cycling");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cycling.get() && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(cycling.get()).isFalse(); assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(5));
            assertThat(db.presence.admit(db.first.sessionKey())).isFalse();
            assertThat(db.presence.admit(db.second.sessionKey())).isTrue();
            assertThat(db.presence.unconfirmedTerminations()).hasSize(1);
            var pending = db.commands.find(first.commandId()).orElseThrow();
            assertThat(pending.state()).isEqualTo(audit ? State.DONE : State.PENDING);
            if (audit) assertThat(pending.resultMessage()).isEqualTo(org.ipro.telemetry.api.SessionTerminationService.RESULT_AUDIT_UNCONFIRMED);
            db.executor.executeCycle();
            assertThat(db.commands.find(first.commandId()).orElseThrow().resultMessage()).isNull();
            assertThat(db.commands.find(first.commandId()).orElseThrow().state()).isEqualTo(State.DONE);
            assertThat(db.presence.unconfirmedTerminations()).isEmpty();
        } finally { released.countDown(); executor.destroy(); }
    }
    private void inspect(Fixture db) {
        var command = db.request(db.first);
        var before = db.commands.inspect(command.commandId()).orElseThrow();
        assertThat(before.command()).isEqualTo(command); assertThat(before.session().state()).isEqualTo("ACTIVE");
        assertThat(before.readAt()).isAfterOrEqualTo(command.createdAt());
        db.executor.executeCycle();
        db.jdbc.update("UPDATE diag_session SET state='ENDED',end_reason='REVOKED' WHERE session_key=?", db.first.sessionKey());
        assertThat(db.commands.inspect(command.commandId()).orElseThrow().session().state()).isEqualTo("ENDED");
        db.jdbc.update("UPDATE diag_session SET user_id='Alice' WHERE session_key=?", db.first.sessionKey());
        assertThat(db.commands.inspect(command.commandId()).orElseThrow().session()).isNull();
        assertThat(db.commands.inspect(UUID.randomUUID())).isEmpty();
    }
    private void selected(Fixture db) throws Exception {
        var command=db.request(db.first); db.executor.executeCycle();
        var result=db.commands.find(command.commandId()).orElseThrow();
        assertThat(result.state()).isEqualTo(State.DONE); assertThat(result.resultCode()).isEqualTo("REVOKED");
        assertThat(result.appliedAt()).isNotNull(); assertThat(db.presence.admit(db.first.sessionKey())).isFalse();
        assertThat(db.presence.admit(db.second.sessionKey())).isTrue(); assertThat(db.state(db.first)).isEqualTo("CLOSING");
        db.executor.executeCycle(); assertThat(db.commands.find(command.commandId())).contains(result);
        var registry=db.clock.dialect(db.ddl).requireRegistry();
        // A later stale ACTIVE snapshot may not undo the locally applied/confirmed revocation.
        var stale=new DiagnosticRegistry.SessionSnapshot(db.first.sessionKey(),db.run,"alice",null,null,null,null,0,null,null,null,
                DiagnosticRegistry.SessionState.ACTIVE,null,1000);
        assertThat(registry.publishSession(db.ddl,2,stale,Instant.now())).isFalse();
        var publication=db.presence.snapshotForPublication(null,64);
        var local=publication.sessions().stream().filter(value->value.session().sessionKey().equals(db.first.sessionKey())).findFirst().orElseThrow();
        assertThat(local.closing()).isTrue();
        registry.endActiveSessions(db.ddl,2,db.run,List.of(db.first.sessionKey()),Instant.now(),1001);
        assertThat(db.state(db.first)).isEqualTo("ENDED");
        assertThat(db.jdbc.queryForObject("SELECT end_reason FROM diag_session WHERE session_key=?",String.class,db.first.sessionKey())).isEqualTo("REVOKED");
    }
    private void expiry(Fixture db) {
        var expired=db.request(db.first);
        db.jdbc.update("UPDATE diag_command SET created_at=?,expires_at=? WHERE command_id=?",OffsetDateTime.now().minusMinutes(5),OffsetDateTime.now().minusMinutes(1),expired.commandId());
        var unsupported=db.request(db.second); db.jdbc.update("UPDATE diag_command SET protocol_version=99 WHERE command_id=?",unsupported.commandId());
        db.executor.executeCycle();
        assertThat(db.commands.find(expired.commandId()).orElseThrow().state()).isEqualTo(State.EXPIRED);
        assertThat(db.commands.find(unsupported.commandId()).orElseThrow().state()).isEqualTo(State.UNSUPPORTED);
        assertThat(db.presence.admit(db.first.sessionKey())).isTrue(); assertThat(db.presence.admit(db.second.sessionKey())).isTrue();
        var absent=db.request(db.first); db.presence.logout(db.first.sessionKey()); db.executor.executeCycle();
        assertThat(db.commands.find(absent.commandId()).orElseThrow().resultCode()).isEqualTo("NOT_FOUND");
        // A different run cannot consume this owner's pending commands.
        var pending=db.request(db.second);
        db.jdbc.update("UPDATE diag_command SET target_run_id=? WHERE command_id=?",UUID.randomUUID(),pending.commandId());
        db.executor.executeCycle(); assertThat(db.commands.find(pending.commandId()).orElseThrow().state()).isEqualTo(State.PENDING);
    }
    private void recovery(Fixture db) throws Exception {
        var fail=new AtomicBoolean(true); DataSource failed=failAcknowledgements(db.source,fail,false);
        var shortLived=new SessionTerminationServiceImpl(db.jdbc,db.clock,true,Duration.ofSeconds(2),Duration.ofMinutes(10),2,500,5, CommandAuditStub.INSTANCE);
        var command=shortLived.request(UUID.randomUUID(),db.first,"short request"); var waiting=db.request(db.second);
        try(var wrapped=new ExecutorCloser(db.newExecutor(failed,db.identity,1,1))){
            assertThatThrownBy(wrapped.value::executeCycle).isInstanceOf(RuntimeException.class);
            assertThat(db.presence.unconfirmedTerminations()).hasSize(1); assertThat(db.presence.admit(db.first.sessionKey())).isFalse();
            assertThat(db.state(db.first)).isEqualTo("ACTIVE"); // DB transaction rolled back, local effect did not.
            db.presence.logout(db.first.sessionKey());
            db.clock.dialect(db.ddl).requireRegistry().endActiveSessions(db.ddl,2,db.run,List.of(db.first.sessionKey()),Instant.now(),2);
            var endedAt=db.jdbc.queryForObject("SELECT state_changed_at FROM diag_session WHERE session_key=?",OffsetDateTime.class,db.first.sessionKey());
            assertThat(db.state(db.first)).isEqualTo("ENDED");
            assertThatThrownBy(wrapped.value::executeCycle).isInstanceOf(RuntimeException.class);
            assertThat(db.presence.admit(db.second.sessionKey())).isTrue();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(Instant.now().isBefore(command.expiresAt())&&System.nanoTime()<deadline)Thread.sleep(25);
            assertThat(Instant.now()).isAfterOrEqualTo(command.expiresAt()); fail.set(false); wrapped.value.executeCycle();
            var result=db.commands.find(command.commandId()).orElseThrow();
            assertThat(result.state()).isEqualTo(State.DONE); assertThat(result.resultCode()).isEqualTo("REVOKED");
            assertThat(db.state(db.first)).isEqualTo("ENDED");
            assertThat(db.jdbc.queryForObject("SELECT state_changed_at FROM diag_session WHERE session_key=?",OffsetDateTime.class,db.first.sessionKey())).isEqualTo(endedAt);
            assertThat(db.jdbc.queryForObject("SELECT end_reason FROM diag_session WHERE session_key=?",String.class,db.first.sessionKey())).isEqualTo("REVOKED");
            assertThat(db.commands.find(waiting.commandId()).orElseThrow().state()).isEqualTo(State.DONE);
            assertThat(db.presence.unconfirmedTerminations()).isEmpty();
        }
    }
    private void commit(Fixture db) {
        var once=new AtomicBoolean(true); DataSource uncertain=failAcknowledgements(db.source,once,true);
        var command=db.request(db.first);
        try(var wrapped=new ExecutorCloser(db.newExecutor(uncertain,db.identity,32,256))){
            assertThatThrownBy(wrapped.value::executeCycle).isInstanceOf(RuntimeException.class);
            var saved=db.commands.find(command.commandId()).orElseThrow(); assertThat(saved.state()).isEqualTo(State.DONE);
            assertThat(db.presence.unconfirmedTerminations()).hasSize(1);
            db.presence.logout(db.first.sessionKey()); db.jdbc.update("UPDATE diag_session SET state='ENDED' WHERE session_key=?",db.first.sessionKey());
            wrapped.value.executeCycle();
            var confirmed = db.commands.find(command.commandId()).orElseThrow();
            assertThat(confirmed.state()).isEqualTo(saved.state()); assertThat(confirmed.appliedAt()).isEqualTo(saved.appliedAt());
            assertThat(confirmed.completedAt()).isEqualTo(saved.completedAt()); assertThat(confirmed.resultMessage()).isNull();
            assertThat(db.presence.unconfirmedTerminations()).isEmpty(); assertThat(db.state(db.first)).isEqualTo("ENDED");
        }
    }
    private void migration(Fixture db) throws Exception {
        try(var ddl=db.ddl.createStatement()) {
            ddl.execute("ALTER TABLE diag_session DROP CONSTRAINT ck_diag_session_state");
            ddl.execute("ALTER TABLE diag_session ADD CONSTRAINT ck_diag_session_state CHECK(state IN ('ACTIVE','REVOKED','CLOSING','ENDED'))");
        }
        db.jdbc.update("UPDATE diag_session SET state='REVOKED',state_changed_at=?,published_at=?,snapshot_version=42 WHERE session_key=?",
                OffsetDateTime.now().minusHours(2),OffsetDateTime.now().minusHours(1),db.first.sessionKey());
        var before=db.jdbc.queryForMap("SELECT state_changed_at,published_at,snapshot_version FROM diag_session WHERE session_key=?",db.first.sessionKey());
        db.migrate(); db.migrate(); assertThat(db.state(db.first)).isEqualTo("CLOSING");
        assertThat(db.jdbc.queryForMap("SELECT state_changed_at,published_at,snapshot_version FROM diag_session WHERE session_key=?",db.first.sessionKey())).isEqualTo(before);
        assertThatThrownBy(()->db.jdbc.update("UPDATE diag_session SET state='REVOKED' WHERE session_key=?",db.first.sessionKey())).isInstanceOf(RuntimeException.class);
    }
    private void saving(Fixture db) throws Exception {
        var command=db.request(db.first); db.jdbc.execute("CREATE TABLE business_probe(id integer PRIMARY KEY,saved_value integer)"); db.jdbc.update("INSERT INTO business_probe VALUES(1,0)");
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        try(var workers=Executors.newSingleThreadExecutor()){
            var saving=workers.submit(()->{
                assertThat(db.presence.admit(db.first.sessionKey())).isTrue();
                new TransactionTemplate(new DataSourceTransactionManager(db.source)).executeWithoutResult(status->{
                    db.jdbc.update("UPDATE business_probe SET saved_value=1 WHERE id=1"); entered.countDown();
                    try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("save not released");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
                }); return null;
            });
            try{
                assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue(); db.executor.executeCycle();
                assertThat(db.commands.find(command.commandId()).orElseThrow().state()).isEqualTo(State.DONE);
                assertThat(db.presence.admit(db.first.sessionKey())).isFalse(); assertThat(db.presence.admit(db.second.sessionKey())).isTrue();
            }finally{release.countDown();}
            saving.get(10,TimeUnit.SECONDS); assertThat(db.jdbc.queryForObject("SELECT saved_value FROM business_probe WHERE id=1",Integer.class)).isEqualTo(1);
        }
    }
    private static DataSource failAcknowledgements(DataSource source,AtomicBoolean fail,boolean afterCommit) {
        return new DelegatingDataSource(source){@Override public Connection getConnection() throws SQLException{
            var connection=super.getConnection(); var isAck=new AtomicBoolean();
            return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                try{
                    if(method.getName().equals("prepareStatement")&&args[0] instanceof String sql&&sql.startsWith("UPDATE diag_command")){
                        isAck.set(true); if(!afterCommit&&fail.get())throw new SQLException("ACK unavailable","08006");
                    }
                    Object value=method.invoke(connection,args);
                    if(afterCommit&&method.getName().equals("commit")&&isAck.get()&&fail.compareAndSet(true,false))throw new SQLException("Commit reply lost","08006");
                    return value;
                }catch(InvocationTargetException failure){throw failure.getCause();}
            });
        }};
    }
    private static void authenticate(){var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));SecurityContextHolder.setContext(context);}
    private static final class ExecutorCloser implements AutoCloseable{final SessionCommandExecutor value;ExecutorCloser(SessionCommandExecutor value){this.value=value;}@Override public void close(){value.destroy();}}
    static final class Fixture implements AutoCloseable{
        final DriverManagerDataSource source; final JdbcTemplate jdbc; final Connection ddl; final boolean postgres;
        final String schema="command_execution_"+UUID.randomUUID().toString().replace("-","");
        final TelemetryRunIdentity identity=new TelemetryRunIdentity("executor",TelemetryRunIdentity.Kind.DEV,"test");
        final UUID run=UUID.fromString(identity.origin().runId());
        final Target first=new Target(run,UUID.randomUUID(),"alice"),second=new Target(run,UUID.randomUUID(),"alice");
        final DbClock clock;final LocalPresenceRegistry presence;final SessionTerminationServiceImpl commands;final SessionCommandExecutor executor;
        Fixture(boolean postgres)throws Exception{
            this.postgres=postgres;source=postgres?new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"))
                    :new DriverManagerDataSource("jdbc:h2:mem:execution_"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
            jdbc=new JdbcTemplate(source);jdbc.execute("CREATE SCHEMA "+schema);source.setSchema(schema);ddl=source.getConnection();
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),new FileSystemResource("scripts/telemetry-session-commands-"+(postgres?"postgresql":"h2")+".sql")).populate(ddl);migrate();
            jdbc.update("INSERT INTO diag_instance(run_id,instance_id,kind,computer,pid,protocol_version,capabilities,registered_at,heartbeat_at,state,queue_depth,dropped_events,write_errors,snapshot_version) VALUES (?,'test','DEV','test',1,1,'SESSION_TERMINATION',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'UP',0,0,0,1)",run);
            for(var target:List.of(first,second))jdbc.update("INSERT INTO diag_session(session_key,run_id,user_id,running_count,state,state_changed_at,published_at,snapshot_version) VALUES(?,?,?,0,'ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1)",target.sessionKey(),run,target.userId());
            clock=new DbClock(source,Duration.ofMinutes(1),Duration.ofSeconds(2),2);presence=new LocalPresenceRegistry(clock);
            presence.login(first.sessionKey(),"alice",()->true);presence.login(second.sessionKey(),"alice",()->true);
            commands=new SessionTerminationServiceImpl(jdbc,clock,true,Duration.ofMinutes(3),Duration.ofMinutes(10),2,500,5, CommandAuditStub.INSTANCE);
            executor=newExecutor(source,identity,32,256);
        }
        SessionCommandExecutor newExecutor(DataSource source,TelemetryRunIdentity identity,int batch,int maximum){return new SessionCommandExecutor(source,clock,presence,identity,Duration.ofDays(1),batch,maximum,2,500,5, CommandAuditStub.INSTANCE);}
        Command request(Target target){return commands.request(UUID.randomUUID(),target,"termination test");}
        String state(Target target){return jdbc.queryForObject("SELECT state FROM diag_session WHERE session_key=?",String.class,target.sessionKey());}
        void migrate()throws Exception{new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-session-revocation-"+(postgres?"postgresql":"h2")+".sql")).populate(ddl);}
        @Override public void close()throws Exception{try{executor.destroy();jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}finally{ddl.close();}}
    }
}
