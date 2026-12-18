package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.lang.reflect.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class SessionCommandFailureIT {
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }
    static void admin() { SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated("operator",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))); }
    static SessionTerminationServiceImpl service(DataSource source, DbClock clock) {
        return new SessionTerminationServiceImpl(new JdbcTemplate(source),clock,true,Duration.ofMinutes(3),Duration.ofMinutes(10),2,500,5,CommandAuditStub.INSTANCE);
    }
    @FunctionalInterface interface Hook { void before(Connection connection,String sql) throws SQLException; }
    static DataSource hooked(DataSource source, Hook hook) {
        return new DelegatingDataSource(source) {
            @Override public Connection getConnection() throws SQLException {
                Connection connection=super.getConnection();
                return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{Connection.class},(p,m,a)->{
                    try {
                        Object result=m.invoke(connection,a);
                        if(m.getName().equals("prepareStatement") && a[0] instanceof String sql && result instanceof PreparedStatement statement)
                            return Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{PreparedStatement.class},(ps,sm,sa)->{
                                try { if(sm.getName().equals("executeUpdate") || sm.getName().equals("executeQuery")) hook.before(connection,sql); return sm.invoke(statement,sa); }
                                catch(InvocationTargetException e){throw e.getCause();}
                            });
                        return result;
                    } catch(InvocationTargetException e){throw e.getCause();}
                });
            }
        };
    }
    @ParameterizedTest @ValueSource(strings={"40001","40P01","55P03","57014","23514"})
    void admissionRetriesOnlyKnownRollbackConflictsInFreshTransactions(String state) throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(false)) {
            admin(); var attempts=new AtomicInteger(); var connections=new HashSet<Connection>();
            DataSource source=hooked(db.source,(connection,sql)->{
                if(sql.startsWith("INSERT INTO diag_command")) {
                    connections.add(connection);
                    if(attempts.incrementAndGet()<3) throw new SQLException("injected execution failure",state);
                }
            });
            // PostgreSQL-specific 40P01 is intentionally not recognized for H2.
            var commands=service(source,db.clock); UUID id=UUID.randomUUID();
            if(state.equals("40001")) {
                assertThat(commands.request(id,db.first,"bounded retry").commandId()).isEqualTo(id);
                assertThat(attempts).hasValue(3); assertThat(connections).hasSize(3);
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isEqualTo(1);
            } else {
                assertThatThrownBy(()->commands.request(id,db.first,"bounded retry")).isInstanceOf(RuntimeException.class);
                assertThat(attempts).hasValue(1);
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isZero();
            }
        }
    }
    @Test void retryBudgetIsFiniteAndDoesNotApplyALocalEffect() throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(false)) {
            admin(); var attempts=new AtomicInteger();
            var source=hooked(db.source,(connection,sql)->{if(sql.startsWith("INSERT INTO diag_command")){attempts.incrementAndGet();throw new SQLException("rollback","40001");}});
            assertThatThrownBy(()->service(source,db.clock).request(UUID.randomUUID(),db.first,"exhaust retry budget")).isInstanceOf(RuntimeException.class);
            assertThat(attempts).hasValue(3); assertThat(db.presence.admit(db.first.sessionKey())).isTrue();
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isZero();
        }
    }
    @ParameterizedTest @ValueSource(strings={"timeout","cleanup"})
    void failureAfterRealCommitReadsTheSameCommandBeforeReportingTheOutcome(String situation) throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(false)) {
            admin(); var once=new AtomicBoolean(true);
            var source=new DelegatingDataSource(db.source) {
                @Override public Connection getConnection() throws SQLException {
                    var connection=super.getConnection();var admission=new AtomicBoolean();
                    return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{Connection.class},(p,m,a)->{
                        try {
                            if(m.getName().equals("prepareStatement")&&a[0] instanceof String sql&&sql.startsWith("INSERT INTO diag_command"))admission.set(true);
                            Object result=m.invoke(connection,a);
                            if(m.getName().equals("commit")&&admission.get()&&once.compareAndSet(true,false)) {
                                if(situation.equals("timeout"))throw new SQLTimeoutException("reply timed out","HYT00");
                                throw new IllegalStateException("transaction completion failed after commit");
                            }
                            return result;
                        }catch(InvocationTargetException e){throw e.getCause();}
                    });
                }
            };
            UUID id=UUID.randomUUID();var command=service(source,db.clock).request(id,db.first,"commit outcome");
            assertThat(command.commandId()).isEqualTo(id); assertThat(db.commands.find(id)).contains(command);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isEqualTo(1);
        }
    }
    @ParameterizedTest @ValueSource(strings={"terminal","identity","missing"})
    void protocolConflictRetainsEvidenceAndNeverOverwritesTheDatabase(String conflict) throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(false)) {
            admin(); var command=db.request(db.first);
            var source=hooked(db.source,(connection,sql)->{if(sql.startsWith("UPDATE diag_command SET state="))throw new SQLException("ACK unavailable","08006");});
            var executor=db.newExecutor(source,db.identity,1,1);
            try {
                assertThatThrownBy(executor::executeCycle).isInstanceOf(RuntimeException.class);
                assertThat(db.presence.unconfirmedTerminations()).hasSize(1);
                switch(conflict) {
                    case "terminal"->db.jdbc.update("UPDATE diag_command SET state='EXPIRED',completed_at=CURRENT_TIMESTAMP,result_code='EXPIRED' WHERE command_id=?",command.commandId());
                    case "identity"->db.jdbc.update("UPDATE diag_command SET protocol_version=2 WHERE command_id=?",command.commandId());
                    case "missing"->db.jdbc.update("DELETE FROM diag_command WHERE command_id=?",command.commandId());
                }
                var before=db.jdbc.queryForList("SELECT * FROM diag_command");
                assertThatThrownBy(db.executor::executeCycle).isInstanceOf(SessionCommandProtocolException.class);
                assertThat(db.jdbc.queryForList("SELECT * FROM diag_command")).isEqualTo(before);
                assertThat(db.presence.unconfirmedTerminations()).hasSize(1);
                assertThat(db.presence.admit(db.first.sessionKey())).isFalse(); assertThat(db.presence.admit(db.second.sessionKey())).isTrue();
            } finally { executor.destroy(); }
        }
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlRealLockTimeoutDoesNotReplayAdmissionAndAckRetainsTheReceipt() throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(true); var blocker=db.source.getConnection()) {
            admin(); blocker.setAutoCommit(false);
            try(var lock=blocker.createStatement()){lock.execute("LOCK TABLE diag_command IN SHARE MODE");}
            var attempts=new AtomicInteger();
            var source=hooked(db.source,(connection,sql)->{if(sql.startsWith("INSERT INTO diag_command"))attempts.incrementAndGet();});
            UUID id=UUID.randomUUID(); var commands=service(source,db.clock);
            assertThatThrownBy(()->commands.request(id,db.first,"real lock timeout"))
                    .satisfies(e->assertThat(SessionCommandFailures.classify(e,"PostgreSQL")).isEqualTo(SessionCommandFailures.Kind.LOCK_TIMEOUT));
            assertThat(attempts).hasValue(1); blocker.rollback();
            var command=commands.request(id,db.first,"real lock timeout");
            try(var lock=blocker.prepareStatement("SELECT * FROM diag_session WHERE session_key=? FOR UPDATE")){lock.setObject(1,db.first.sessionKey());lock.executeQuery().close();}
            assertThatThrownBy(db.executor::executeCycle)
                    .satisfies(e->assertThat(SessionCommandFailures.classify(e,"PostgreSQL")).isEqualTo(SessionCommandFailures.Kind.LOCK_TIMEOUT));
            var receipt=db.presence.unconfirmedTerminations().getFirst();
            assertThat(db.state(db.first)).isEqualTo("ACTIVE"); assertThat(db.presence.admit(db.first.sessionKey())).isFalse();
            blocker.rollback(); db.executor.executeCycle();
            assertThat(commands.find(command.commandId()).orElseThrow().appliedAt()).isEqualTo(receipt.revokedAt());
            assertThat(db.presence.unconfirmedTerminations()).isEmpty();
        }
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlRealQueryTimeoutDoesNotReplayAdmissionOrLoseAppliedRevocation() throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(true)) {
            admin(); db.jdbc.execute("CREATE FUNCTION acceptance_delay() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(3); RETURN NEW; END $$");
            db.jdbc.execute("CREATE TRIGGER acceptance_delay BEFORE INSERT ON diag_command FOR EACH ROW EXECUTE FUNCTION acceptance_delay()");
            var attempts=new AtomicInteger();
            var source=hooked(db.source,(connection,sql)->{if(sql.startsWith("INSERT INTO diag_command"))attempts.incrementAndGet();});
            var commands=service(source,db.clock); UUID id=UUID.randomUUID();
            assertThatThrownBy(()->commands.request(id,db.first,"real statement timeout"))
                    .satisfies(e->assertThat(SessionCommandFailures.classify(e,"PostgreSQL")).isEqualTo(SessionCommandFailures.Kind.QUERY_TIMEOUT));
            assertThat(attempts).hasValue(1); db.jdbc.execute("DROP TRIGGER acceptance_delay ON diag_command");
            var command=commands.request(id,db.first,"real statement timeout");
            db.jdbc.execute("CREATE TRIGGER acceptance_delay BEFORE UPDATE ON diag_command FOR EACH ROW EXECUTE FUNCTION acceptance_delay()");
            assertThatThrownBy(db.executor::executeCycle)
                    .satisfies(e->assertThat(SessionCommandFailures.classify(e,"PostgreSQL")).isEqualTo(SessionCommandFailures.Kind.QUERY_TIMEOUT));
            assertThat(db.presence.unconfirmedTerminations()).hasSize(1); assertThat(db.presence.admit(db.first.sessionKey())).isFalse();
            assertThat(db.state(db.first)).isEqualTo("ACTIVE");
            db.jdbc.execute("DROP TRIGGER acceptance_delay ON diag_command"); db.executor.executeCycle();
            assertThat(commands.find(command.commandId()).orElseThrow().state()).isEqualTo(State.DONE);
        }
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlRealDeadlockRetriesTheCommandInANewTransaction() throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(true); var blocker=db.source.getConnection(); var pool=Executors.newSingleThreadExecutor()) {
            admin(); db.jdbc.execute("CREATE TABLE acceptance_locks(id integer PRIMARY KEY,value integer)"); db.jdbc.execute("INSERT INTO acceptance_locks VALUES(1,0),(2,0)");
            blocker.setAutoCommit(false);
            try(var statement=blocker.createStatement()){statement.execute("SET LOCAL deadlock_timeout='5s'");statement.execute("SET LOCAL statement_timeout='8s'");statement.executeUpdate("UPDATE acceptance_locks SET value=1 WHERE id=2");}
            var firstLocked=new CountDownLatch(1); var secondWaiting=new CountDownLatch(1); var attempts=new AtomicInteger(); var observed=new AtomicReference<SQLException>();
            var opponent=pool.submit(()->{
                try { if(!firstLocked.await(5,TimeUnit.SECONDS))throw new AssertionError("first lock missing");secondWaiting.countDown();
                    try(var statement=blocker.createStatement()){statement.executeUpdate("UPDATE acceptance_locks SET value=2 WHERE id=1");} blocker.commit();
                } catch(Exception e){throw new RuntimeException(e);} return null;
            });
            var source=hooked(db.source,(connection,sql)->{
                if(sql.startsWith("INSERT INTO diag_command") && attempts.incrementAndGet()==1) {
                    try(var statement=connection.createStatement()) {
                        statement.execute("SET LOCAL deadlock_timeout='50ms'"); statement.executeUpdate("UPDATE acceptance_locks SET value=3 WHERE id=1"); firstLocked.countDown();
                        try{if(!secondWaiting.await(5,TimeUnit.SECONDS))throw new SQLException("opponent missing");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new SQLException(e);}
                        try{statement.executeUpdate("UPDATE acceptance_locks SET value=4 WHERE id=2");}catch(SQLException e){observed.set(e);throw e;}
                    }
                }
            });
            var command=service(source,db.clock).request(UUID.randomUUID(),db.first,"real deadlock"); opponent.get(10,TimeUnit.SECONDS);
            assertThat((Throwable)observed.get()).isNotNull(); assertThat(observed.get().getSQLState()).isEqualTo("40P01");
            assertThat(attempts).hasValue(2); assertThat(db.commands.find(command.commandId())).contains(command);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isEqualTo(1);
        }
    }
    @Test void shutdownWhileWaitingForAdmissionCannotApplyTheCommand() throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(false); var pool=Executors.newSingleThreadExecutor()) {
            admin(); var command=db.request(db.first);
            var batchReached=new CountDownLatch(1);var proceed=new CountDownLatch(1);var checkedOutside=new CountDownLatch(1);
            var stopped=new AtomicBoolean(); var checks=new AtomicInteger();
            var source=hooked(db.source,(connection,sql)->{
                if(sql.contains("AND state='PENDING' ORDER BY")) {
                    batchReached.countDown();
                    try{if(!proceed.await(5,TimeUnit.SECONDS))throw new SQLException("batch not released");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new SQLException(e);}
                }
            });
            var executor=db.newExecutor(source,db.identity,1,1);
            var field=LocalPresenceRegistry.class.getDeclaredField("admission");field.setAccessible(true);var admission=field.get(db.presence);
            try {
                var cycle=pool.submit(()->executor.executeCycle(()->{boolean accepting=!stopped.get();int n=checks.incrementAndGet();if(n==2)checkedOutside.countDown();return accepting;}));
                assertThat(batchReached.await(5,TimeUnit.SECONDS)).isTrue();
                synchronized(admission) {
                    proceed.countDown();assertThat(checkedOutside.await(5,TimeUnit.SECONDS)).isTrue();stopped.set(true);
                }
                cycle.get(5,TimeUnit.SECONDS);
                assertThat(db.presence.admit(db.first.sessionKey())).isTrue(); assertThat(db.presence.unconfirmedTerminations()).isEmpty();
                assertThat(db.commands.find(command.commandId()).orElseThrow().state()).isEqualTo(State.PENDING);
            } finally {proceed.countDown();executor.destroy();}
        }
    }
    @ParameterizedTest @ValueSource(strings={"expired","stale","shutdown"})
    void pauseOrStopBetweenBatchReadAndFirstApplicationRechecksAdmission(String situation) throws Exception {
        try(var db=new SessionCommandExecutionIT.Fixture(false)) {
            admin(); var command=db.request(db.first); var clock=org.mockito.Mockito.spy(db.clock);
            var stopped=new AtomicBoolean(); var once=new AtomicBoolean(true);
            var source=hooked(db.source,(connection,sql)->{
                if(sql.contains("AND state='PENDING' ORDER BY") && once.compareAndSet(true,false)) {
                    if(situation.equals("shutdown")) stopped.set(true);
                    else org.mockito.Mockito.doReturn(new DbClock.Reading(situation.equals("stale") ? DbClock.Quality.STALE : DbClock.Quality.SYNCED,
                            command.expiresAt().plusSeconds(1),null,null,null,null)).when(clock).reading();
                }
            });
            var executor=new SessionCommandExecutor(source,clock,db.presence,db.identity,Duration.ofDays(1),1,1,2,500,5,CommandAuditStub.INSTANCE);
            try {
                executor.executeCycle(()->!stopped.get());
                assertThat(db.presence.admit(db.first.sessionKey())).isTrue();
                assertThat(db.commands.find(command.commandId()).orElseThrow().state()).isEqualTo(situation.equals("expired") ? State.EXPIRED : State.PENDING);
                if(!situation.equals("expired")) {
                    stopped.set(false); org.mockito.Mockito.doCallRealMethod().when(clock).reading(); executor.executeCycle();
                    assertThat(db.commands.find(command.commandId()).orElseThrow().state()).isEqualTo(State.DONE);
                }
            } finally { executor.destroy(); }
        }
    }
}
