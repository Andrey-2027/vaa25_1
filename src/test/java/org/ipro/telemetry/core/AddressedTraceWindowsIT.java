package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TraceLimits;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.Window;
import org.ipro.telemetry.api.TraceService.WindowConflictException;
import org.ipro.telemetry.model.OperationLogEntity;
import org.ipro.telemetry.model.TraceSettingsEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.MDC;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class AddressedTraceWindowsIT {
    @Test void h2ControlsAndPinnedRoots() throws Exception { try (var db = fixture(false)) { controls(db); } }
    @Test void h2ConcurrentCommands() throws Exception { try (var db = fixture(false)) { concurrent(db); } }
    @Test void h2PriorityExpiryAndRevision() throws Exception { try (var db = fixture(false)) { expiry(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlControlsAndPinnedRoots() throws Exception { try (var db = fixture(true)) { controls(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlConcurrentCommands() throws Exception { try (var db = fixture(true)) { concurrent(db); } }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlPriorityExpiryAndRevision() throws Exception { try (var db = fixture(true)) { expiry(db); } }

    private void controls(Fixture db) throws Exception {
        var all = db.trace.startWindow(Scope.all(), 10);
        var user = db.trace.startWindow(Scope.user("alice"), 5);
        var scope = Scope.session(db.run, db.first, "alice");
        var first = db.trace.startWindow(scope, 2);
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(first);
        assertThat(db.trace.effectiveWindow("alice", db.run, db.second)).isEqualTo(user);
        assertThat(db.trace.effectiveWindow("other", db.run, null)).isEqualTo(all);
        assertThat(db.trace.effectiveWindow("alice", UUID.randomUUID(), db.first)).isEqualTo(user);

        var operations = new OperationContext(db.identity, new PerfCounterStore(60), () -> "alice",
                new TraceDumpHandler(db.sink, 5), 64, TraceLimits.DEFAULT, true, db.presence, db.trace);
        try (var bound = SessionKeys.bind(db.first)) {
            Operation root = (Operation) operations.beginFrame("pinned");
            var replacement = db.trace.replaceWindow(scope, first.windowId(), 3);
            assertThat(replacement.windowId()).isNotEqualTo(first.windowId());
            assertThat(root.getTraceWindow()).isEqualTo(first);
            assertThat(root.isTraceActive()).isTrue();
            assertThatThrownBy(() -> db.trace.stopWindow(scope, first.windowId())).isInstanceOf(WindowConflictException.class);
            assertThatThrownBy(() -> db.trace.replaceWindow(scope, first.windowId(), 4)).isInstanceOf(WindowConflictException.class);
            assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(replacement);
            // Capture begins at each root, not at the earlier HTTP filter invocation.
            operations.endFrame(root, 1_000_000, null);
            Operation next = (Operation) operations.beginFrame("next-window");
            assertThat(next.getTraceWindow()).isEqualTo(replacement);
            db.trace.stopWindow(scope, replacement.windowId());
            assertThat(next.getTraceWindow()).isEqualTo(replacement);
            operations.endFrame(next, 1_000_000, null);
        }
        db.sink.flush();
        var saved = db.jdbc.queryForList("SELECT trace_window_id,payload FROM operation_log WHERE event_type='TRACE' ORDER BY id");
        assertThat(saved).hasSize(2);
        assertThat(saved.getFirst().get("trace_window_id")).isEqualTo(first.windowId());
        assertThat(saved.getFirst().get("payload").toString()).contains("\"traceWindowId\":\"" + first.windowId(), "\"traceUntil\":\"" + first.traceUntil());
        assertThat(db.sink.getState().failedBatches()).isZero();
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(user);
        // Old API modifies USER/ALL and cannot erase a SESSION scope belonging to the same login.
        var session = db.trace.startWindow(scope, 2);
        db.trace.stopTrace("alice"); db.trace.stopAllTraces();
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(session);
        assertThat(db.trace.effectiveWindow("alice", db.run, db.second)).isNull();
        db.trace.startTrace("alice", 2); db.trace.startTrace("alice", 3);
        assertThat(db.trace.activeTraces()).extracting(TraceService.TraceWindow::userId).containsExactly("alice");
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE scope_key='USER:alice'", Integer.class)).isEqualTo(1);
        // A remote stop may already have removed the DB row while this node still has its cache.
        db.jdbc.update("DELETE FROM trace_settings WHERE scope_type='USER'");
        db.trace.stopAllTraces();
        assertThat(db.trace.effectiveWindow("alice", db.run, db.second)).isNull();
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(session);
        for (Scope bad : List.of(Scope.session(UUID.randomUUID(), db.first, "alice"),
                Scope.session(db.run, db.first, "wrong"), Scope.session(db.run, UUID.randomUUID(), "alice")))
            assertThatThrownBy(() -> db.trace.startWindow(bad, 2)).isInstanceOf(RuntimeException.class);
        var old = SecurityContextHolder.getContext();
        try {
            authenticate(false);
            assertThatThrownBy(() -> db.trace.startWindow(scope, 2)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> db.trace.stopWindow(scope, session.windowId())).isInstanceOf(AccessDeniedException.class);
        } finally { SecurityContextHolder.setContext(old); }
        // Ended local login stops SESSION immediately, before the next database publication.
        db.trace.stopTrace("alice"); db.presence.logout(db.first);
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isNull();
        db.jdbc.update("UPDATE diag_session SET state='ENDED' WHERE session_key=?", db.first);
        try (var connection = db.source.getConnection()) {
            db.trace.readAddressedWindows(connection, 2, Instant.now(), db.run);
        }
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE scope_type='SESSION'", Integer.class)).isZero();
    }

    private void expiry(Fixture db) throws Exception {
        var all = db.trace.startWindow(Scope.all(), 10);
        var user = db.trace.startWindow(Scope.user("alice"), 5);
        var session = db.trace.startWindow(Scope.session(db.run, db.first, "alice"), 1);
        long revision = db.trace.localWindowRevision();
        var newer = db.trace.replaceWindow(Scope.user("alice"), user.windowId(), 5);
        db.trace.applyAddressedWindows(List.of(all, user, session), db.clock.lastAnchor(), revision);
        assertThat(db.trace.effectiveWindow("alice", db.run, db.second)).isEqualTo(newer);
        db.nanos.addAndGet(TimeUnit.SECONDS.toNanos(62));
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(newer);
        db.nanos.addAndGet(TimeUnit.SECONDS.toNanos(240));
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isEqualTo(all);
        db.nanos.addAndGet(TimeUnit.SECONDS.toNanos(300));
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isNull();
        // Same window cannot regain time from replay of an older anchor.
        db.trace.applyAddressedWindows(List.of(session), db.clock.lastAnchor(), db.trace.localWindowRevision());
        assertThat(db.trace.effectiveWindow("alice", db.run, db.first)).isNull();
    }

    private void concurrent(Fixture db) throws Exception {
        var scope = Scope.user("race");
        var peerClock = new DbClock(db.source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
        var peer = new TraceServiceImpl(db.jdbc, () -> db.sink, true, peerClock, true, true, db.presence);
        var latch = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var one = threads.submit(() -> command(latch, () -> db.trace.startWindow(scope, 2)));
            var two = threads.submit(() -> command(latch, () -> peer.startWindow(scope, 2)));
            latch.countDown();
            var replies = List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
            assertThat(replies.stream().filter(Window.class::isInstance)).hasSize(1);
            assertThat(replies.stream().filter(WindowConflictException.class::isInstance)).hasSize(1);
            Window initial = replies.stream().filter(Window.class::isInstance).map(Window.class::cast).findFirst().orElseThrow();
            var replace = new CountDownLatch(1);
            var a = threads.submit(() -> command(replace, () -> db.trace.replaceWindow(scope, initial.windowId(), 3)));
            var b = threads.submit(() -> command(replace, () -> peer.replaceWindow(scope, initial.windowId(), 4)));
            replace.countDown();
            var results = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertThat(results.stream().filter(Window.class::isInstance)).hasSize(1);
            assertThat(results.stream().filter(WindowConflictException.class::isInstance)).hasSize(1);
            assertThatThrownBy(() -> peer.stopWindow(scope, initial.windowId())).isInstanceOf(WindowConflictException.class);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings", Integer.class)).isEqualTo(1);
        }
    }
    private Object command(CountDownLatch latch, java.util.concurrent.Callable<Window> action) throws Exception {
        authenticate(true);
        try { latch.await(5, TimeUnit.SECONDS); return action.call(); }
        catch (WindowConflictException conflict) { return conflict; }
        finally { SecurityContextHolder.clearContext(); }
    }
    private static void authenticate(boolean admin) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", null,
                List.of(new SimpleGrantedAuthority(admin ? "ROLE_ADMIN" : "ROLE_USER"))));
        SecurityContextHolder.setContext(context);
    }
    static Fixture fixture(boolean postgres) throws Exception {
        return new Fixture(postgres ? new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"))
                : new DriverManagerDataSource("jdbc:h2:mem:addressed_" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""), postgres);
    }
    static final class Fixture implements AutoCloseable {
        final DriverManagerDataSource source; final JdbcTemplate jdbc; final SessionFactory factory;
        final java.sql.Connection ddl;
        final String schema = "addressed_" + UUID.randomUUID().toString().replace("-", "");
        final AtomicLong nanos = new AtomicLong(System.nanoTime()); final DbClock clock; final LocalPresenceRegistry presence;
        final TelemetryRunIdentity identity = new TelemetryRunIdentity("addressed", TelemetryRunIdentity.Kind.DEV, "test");
        final UUID run = UUID.fromString(identity.origin().runId()), first = UUID.randomUUID(), second = UUID.randomUUID();
        final TraceServiceImpl trace; final AsyncEventSink sink;
        final org.springframework.security.core.context.SecurityContext oldSecurity = SecurityContextHolder.getContext();
        final Map<String,String> oldMdc = MDC.getCopyOfContextMap(); final boolean oldEnabled = TelemetryGuard.isEnabled();
        Fixture(DriverManagerDataSource source, boolean postgres) throws Exception {
            this.source = source; jdbc = new JdbcTemplate(source); jdbc.execute("CREATE SCHEMA " + schema); source.setSchema(schema);
            var registry = new StandardServiceRegistryBuilder().applySettings(Map.of("hibernate.connection.datasource", source,
                    "hibernate.default_schema", schema, "hibernate.hbm2ddl.auto", "create", "hibernate.hbm2ddl.halt_on_error", "true")).build();
            factory = new MetadataSources(registry).addAnnotatedClass(OperationLogEntity.class).addAnnotatedClass(TraceSettingsEntity.class)
                    .buildMetadata().buildSessionFactory();
            // H2 2.4.240 CHECK IN caches its creating session; keep that DDL connection alive like the application's pool.
            ddl = source.getConnection();
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-trace-windows-prepare-" + (postgres ? "postgresql" : "h2") + ".sql"),
                    new FileSystemResource("scripts/telemetry-trace-windows-finalize-" + (postgres ? "postgresql" : "h2") + ".sql"),
                    new FileSystemResource("scripts/telemetry-trace-application-" + (postgres ? "postgresql" : "h2") + ".sql")).populate(ddl);
            long start = nanos.get(); Instant wall = Instant.now();
            clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2, nanos::get, () -> wall.plusNanos(nanos.get()-start));
            presence = new LocalPresenceRegistry(clock); presence.login(first, "alice", () -> true); presence.login(second, "alice", () -> true);
            jdbc.update("""
                    INSERT INTO diag_instance(run_id,instance_id,kind,computer,pid,protocol_version,capabilities,registered_at,
                        heartbeat_at,state,queue_depth,dropped_events,write_errors,snapshot_version)
                    VALUES (?,'test','DEV','test',1,1,'SESSION_TRACE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'UP',0,0,0,1)
                    """, run);
            for (UUID session : List.of(first, second)) jdbc.update("""
                    INSERT INTO diag_session(session_key,run_id,user_id,running_count,state,state_changed_at,snapshot_version,published_at)
                    VALUES (?,?,'alice',0,'ACTIVE',CURRENT_TIMESTAMP,1,CURRENT_TIMESTAMP)
                    """, session, run);
            sink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(source), 64);
            trace = service(); authenticate(true); TelemetryGuard.setEnabled(true);
        }
        TraceServiceImpl service() { return new TraceServiceImpl(jdbc, () -> sink, true, clock, true, true, presence); }
        @Override public void close() throws Exception {
            try { sink.close(); factory.close(); jdbc.execute("DROP SCHEMA " + schema + " CASCADE"); }
            finally {
                ddl.close();
                SecurityContextHolder.setContext(oldSecurity); TelemetryGuard.setEnabled(oldEnabled);
                if (oldMdc == null) MDC.clear(); else MDC.setContextMap(oldMdc);
            }
        }
    }
}
