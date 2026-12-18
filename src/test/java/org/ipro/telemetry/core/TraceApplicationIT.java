package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.TraceService.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class TraceApplicationIT {
    @Test void h2PublicationAfterApplication() throws Exception { roundtrip(false, false); }
    @Test void h2RejectedSnapshot() throws Exception { roundtrip(false, true); }
    @Test void h2PagedAcknowledgements() throws Exception { pages(false); }
    @Test void h2UnknownApplicationTimeRoundtrip() throws Exception { unknownTime(false); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlPublicationAfterApplication() throws Exception { roundtrip(true, false); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlRejectedSnapshot() throws Exception { roundtrip(true, true); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlPagedAcknowledgements() throws Exception { pages(true); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlUnknownApplicationTimeRoundtrip() throws Exception { unknownTime(true); }

    private void unknownTime(boolean postgres) throws Exception {
        try (var db = AddressedTraceWindowsIT.fixture(postgres); var connection = db.source.getConnection()) {
            var window = UUID.randomUUID();
            var until = db.jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class).plusMinutes(2).toInstant();
            var registry = db.clock.dialect(connection).requireRegistry(true);
            var snapshot = new DiagnosticRegistry.SessionSnapshot(db.first, db.run, "alice", null, null, null,
                    null, 0, null, null, null, DiagnosticRegistry.SessionState.ACTIVE, null, 2, window, until, null);
            connection.setAutoCommit(false);
            assertThat(registry.publishSession(connection, 2, snapshot, until.minusSeconds(120))).isTrue();
            registry.publishTraceApplications(connection, 2, java.util.List.of(snapshot));
            connection.commit();
            var reader = new RegistryReadService(db.source, db.clock, true, Duration.ofHours(1), 1000, 2, 500, 5, true);
            var row = reader.read(RegistryReader.Request.current()).sessions().stream()
                    .filter(value -> value.sessionKey().equals(db.first)).findFirst().orElseThrow();
            assertThat(row.appliedTraceWindowId()).isEqualTo(window);
            assertThat(row.appliedTraceUntil()).isEqualTo(until);
            assertThat(row.traceAppliedAt()).isNull();
        }
    }

    private void roundtrip(boolean postgres, boolean reject) throws Exception {
        try (var db = AddressedTraceWindowsIT.fixture(postgres)) {
            var adminClock = new DbClock(db.source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
            var remote = new TraceServiceImpl(db.jdbc, () -> db.sink, true, adminClock, true, true, new LocalPresenceRegistry(adminClock));
            var scope = Scope.session(db.run, db.first, "alice");
            var requested = remote.startWindow(scope, 2);
            var trace = spy(db.trace);
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var finished = new CountDownLatch(1);
            var once = new AtomicBoolean(); var observed = new AtomicReference<UUID>();
            doAnswer(call -> {
                if (!once.compareAndSet(false, true)) return call.callRealMethod();
                entered.countDown();
                try {
                    if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release cache application");
                    call.callRealMethod();
                    observed.set(trace.traceApplications(db.run).get(db.first).windowId());
                    return null;
                } finally { finished.countDown(); }
            }).when(trace).applyAddressedWindows(anyList(), any(DbClock.Anchor.class), anyLong());
            var publisher = publisher(db, trace);
            try {
                publisher.start(); assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
                // This transaction has committed a heartbeat and the session row, but has not applied the cache yet.
                assertThat(db.jdbc.queryForObject("SELECT heartbeat_at FROM diag_instance WHERE run_id=?", OffsetDateTime.class, db.run)
                        .toInstant()).isAfterOrEqualTo(requested.createdAt());
                assertThat(id(db, db.first)).isNull();
                assertThat(db.jdbc.queryForObject("SELECT trace_applied_at FROM diag_session WHERE session_key=?", OffsetDateTime.class, db.first)).isNull();
                var effective = reject ? trace.replaceWindow(scope, requested.windowId(), 3) : requested;
                // Local application has no extra synchronous acknowledgement transaction.
                assertThat(id(db, db.first)).isNull();
                release.countDown(); assertThat(finished.await(8, TimeUnit.SECONDS)).isTrue();
                assertThat(observed.get()).isEqualTo(effective.windowId());
                await(() -> effective.windowId().equals(id(db, db.first)));
                var firstTime = db.jdbc.queryForObject("SELECT trace_applied_at FROM diag_session WHERE session_key=?", OffsetDateTime.class, db.first);
                assertThat(firstTime).isNotNull();
                assertThat(db.jdbc.queryForObject("SELECT applied_trace_until FROM diag_session WHERE session_key=?", OffsetDateTime.class, db.first)
                        .toInstant()).isEqualTo(effective.traceUntil());
                long version = db.jdbc.queryForObject("SELECT snapshot_version FROM diag_session WHERE session_key=?", Long.class, db.first);
                await(() -> db.jdbc.queryForObject("SELECT snapshot_version FROM diag_session WHERE session_key=?", Long.class, db.first) > version + 1);
                assertThat(db.jdbc.queryForObject("SELECT trace_applied_at FROM diag_session WHERE session_key=?", OffsetDateTime.class, db.first)).isEqualTo(firstTime);
                var reader = new RegistryReadService(db.source, db.clock, true, Duration.ofHours(1), 1000, 2, 500, 5, true);
                var selected = reader.read(RegistryReader.Request.current()).sessions().stream()
                        .filter(row -> row.sessionKey().equals(db.first)).findFirst().orElseThrow();
                assertThat(selected.appliedTraceWindowId()).isEqualTo(effective.windowId());
                assertThat(selected.traceAppliedAt()).isEqualTo(firstTime.toInstant());
                assertThat(selected.appliedTraceUntil()).isEqualTo(effective.traceUntil());

                if (!reject) {
                    var wide = remote.startWindow(Scope.user("alice"), 5);
                    remote.stopWindow(scope, effective.windowId());
                    await(() -> wide.windowId().equals(id(db, db.first)));
                    remote.stopWindow(Scope.user("alice"), wide.windowId());
                    await(() -> id(db, db.first) == null && id(db, db.second) == null);
                    assertThat(db.jdbc.queryForObject("SELECT applied_trace_until FROM diag_session WHERE session_key=?", OffsetDateTime.class, db.first)).isNull();
                    assertThat(db.jdbc.queryForObject("SELECT trace_applied_at FROM diag_session WHERE session_key=?", OffsetDateTime.class, db.first)).isNotNull();
                }
            } finally { release.countDown(); publisher.publishOnShutdown(); publisher.destroy(); }

            // Repeatable migration must not manufacture/replace an application report.
            var before = db.jdbc.queryForList("SELECT * FROM diag_session ORDER BY session_key");
            var ddl = new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-trace-application-" + (postgres ? "postgresql" : "h2") + ".sql"));
            ddl.populate(db.ddl); ddl.populate(db.ddl);
            assertThat(db.jdbc.queryForList("SELECT * FROM diag_session ORDER BY session_key")).isEqualTo(before);
            assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_session SET applied_trace_window_id=?,applied_trace_until=NULL WHERE session_key=?", UUID.randomUUID(), db.second))
                    .isInstanceOf(RuntimeException.class);

            // An obsolete snapshot is unable to overwrite the exact acknowledgement of a newer row.
            try (var connection = db.source.getConnection()) {
                var registry = db.clock.dialect(connection).requireRegistry(true);
                registry.publishTraceApplications(connection, 2, java.util.List.of(new DiagnosticRegistry.SessionSnapshot(
                        db.first, db.run, "alice", null, null, null, null, 0, null, null, null,
                        DiagnosticRegistry.SessionState.ACTIVE, null, 0, UUID.randomUUID(), Instant.now().plusSeconds(60), Instant.now())));
            }
            assertThat(db.jdbc.queryForList("SELECT * FROM diag_session ORDER BY session_key")).isEqualTo(before);
        }
    }

    private void pages(boolean postgres) throws Exception {
        try (var db = AddressedTraceWindowsIT.fixture(postgres)) {
            for (int i=0; i<70; i++) db.presence.login(UUID.randomUUID(), "alice", () -> true);
            var remoteClock = new DbClock(db.source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
            var remote = new TraceServiceImpl(db.jdbc, () -> db.sink, true, remoteClock, true, true, new LocalPresenceRegistry(remoteClock));
            var window = remote.startWindow(Scope.user("alice"), 5);
            var trace = spy(db.trace); var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var once = new AtomicBoolean();
            doAnswer(call -> {
                call.callRealMethod();
                if (once.compareAndSet(false, true)) {
                    entered.countDown();
                    if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release next publication");
                }
                return null;
            }).when(trace).applyAddressedWindows(anyList(), any(DbClock.Anchor.class), anyLong());
            var publisher = publisher(db, trace);
            try {
                publisher.start(); assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_session", Integer.class)).isLessThan(72);
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE applied_trace_window_id IS NOT NULL", Integer.class)).isZero();
                assertThat(trace.traceApplications(db.run)).hasSize(72);
                release.countDown();
                await(() -> db.jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE applied_trace_window_id=?", Integer.class, window.windowId()) == 72);
            } finally { release.countDown(); publisher.publishOnShutdown(); publisher.destroy(); }
        }
    }
    private RegistryPublication publisher(AddressedTraceWindowsIT.Fixture db, TraceServiceImpl trace) {
        return new RegistryPublication(db.source, db.clock, db.identity, db.sink, Duration.ofMillis(100),
                Duration.ofSeconds(3), Duration.ofSeconds(1), 2, 500, 5, trace, Duration.ofDays(7), db.presence);
    }
    private UUID id(AddressedTraceWindowsIT.Fixture db, UUID session) {
        return db.jdbc.queryForObject("SELECT applied_trace_window_id FROM diag_session WHERE session_key=?", UUID.class, session);
    }
    private void await(BooleanSupplier done) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean()) { if (System.nanoTime()>deadline) fail("Timed out waiting for TRACE application publication"); Thread.sleep(25); }
    }
}
