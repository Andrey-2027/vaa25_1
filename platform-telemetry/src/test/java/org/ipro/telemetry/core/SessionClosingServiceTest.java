package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.ipro.telemetry.api.RegistryOperations;
import org.ipro.telemetry.api.SessionTerminator;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.junit.jupiter.api.Test;

class SessionClosingServiceTest {
    private final AtomicLong nanos = new AtomicLong();
    private final LocalPresenceRegistry presence = new LocalPresenceRegistry(nanos::get);
    private final TelemetryRunIdentity identity = new TelemetryRunIdentity("close-test", TelemetryRunIdentity.Kind.DEV, "test");
    private final UUID owner = UUID.fromString(identity.origin().runId());
    private final Instant now = Instant.parse("2026-12-14T12:00:00Z");

    private Target login() { UUID key = UUID.randomUUID(); presence.login(key, "alice", () -> true); return new Target(owner, key, "alice"); }
    private void revoke(Target target) {
        var clock = mock(DbClock.class);
        when(clock.reading()).thenReturn(new DbClock.Reading(DbClock.Quality.SYNCED, now, null, null, null, null));
        presence.terminate(new Command(UUID.randomUUID(), 1, target, "operator", null, "reason", now, now.plusSeconds(180), State.PENDING, null, null, null, null), owner, clock, 32);
    }
    private SessionClosingService service(SessionTerminator closer, int capacity) {
        return new SessionClosingService(presence, closer, identity, Duration.ofDays(1), Duration.ofMinutes(10), 1, capacity);
    }
    @Test void oneDescriptorWaitsForRequestsAndOperationsAndSurvivesDefiniteErrors() {
        var target = login(); var other = login(); var request = presence.enterRequest(target.sessionKey());
        presence.rootStarted(target.sessionKey(), "saving", "save", 0); revoke(target);
        var calls = new AtomicInteger(); var attempts = new AtomicInteger();
        SessionTerminator closer = address -> { attempts.incrementAndGet(); return () -> {
            if (calls.getAndIncrement() == 0) throw new IllegalStateException("queue unavailable");
            return SessionTerminator.Result.CLOSED;
        }; };
        var service = service(closer, 1);
        try {
            service.executeCycle(); assertThat(calls).hasValue(0); assertThat(attempts).hasValue(1);
            request.close(); service.executeCycle(); assertThat(calls).hasValue(0);
            presence.rootFinished("saving", 1, false, null); service.executeCycle();
            assertThat(presence.isClosing(target)).isTrue(); assertThat(service.pendingAttempts()).isEqualTo(1);
            service.executeCycle(); assertThat(attempts).hasValue(1); assertThat(calls).hasValue(2);
            assertThat(presence.hasSession(target.sessionKey(), "alice")).isFalse(); assertThat(presence.admit(other.sessionKey())).isTrue();
            assertThat(presence.unconfirmedTerminations()).hasSize(1);
        } finally { service.destroy(); }
    }
    @Test void capacityDoesNotEvictPendingAttemptAndWarningUsesMonotonicAge() {
        var first = login(); var second = login(); revoke(first); revoke(second);
        var done = new java.util.concurrent.atomic.AtomicBoolean(); var began = new AtomicInteger();
        var service = service(address -> { began.incrementAndGet(); return () -> done.get() ? SessionTerminator.Result.CLOSED : SessionTerminator.Result.WAITING_LOCK; }, 1);
        try {
            for (int i = 0; i < 10; i++) service.executeCycle();
            assertThat(service.pendingAttempts()).isEqualTo(1); assertThat(began).hasValue(1);
            nanos.set(Duration.ofMinutes(11).toNanos());
            var publication = presence.snapshotForPublication(null, 64).sessions().stream().filter(item -> item.closure().state().equals("WAITING_LOCK")).findFirst().orElseThrow();
            assertThat(publication.closure().delayed()).isTrue(); assertThat(publication.closure().waitMillis()).isEqualTo(660_000);
            // The publisher decodes the evidence without changing the existing operations schema.
            var json = "{\"schemaVersion\":2,\"closure\":{\"state\":\"WAITING_LOCK\",\"waitMillis\":660000,\"delayed\":true}}";
            assertThat(RegistryOperations.readClosure(json).delayed()).isTrue();
            assertThat(RegistryOperations.readClosure(json.replace("660000", "-1"))).isNull();
            assertThat(RegistryOperations.readClosure("{}")).isNull();
            done.set(true); for (int i = 0; i < 4; i++) service.executeCycle();
            assertThat(began).hasValue(2); assertThat(presence.snapshot().sessions()).isEmpty();
        } finally { service.destroy(); }
    }

    @Test void stoppingDoesNotWaitForOrInterruptAnAdmittedLifecycleCallback() throws Exception {
        revoke(login()); revoke(login());
        var entered = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1); var calls = new AtomicInteger(); var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var service = new SessionClosingService(presence, target -> () -> {
            calls.incrementAndGet(); entered.countDown();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException error) { interrupted.set(true); Thread.currentThread().interrupt(); }
            finally { finished.countDown(); }
            return SessionTerminator.Result.CLOSED;
        }, identity, Duration.ofMillis(20), Duration.ofMinutes(10), 2, 2);
        try {
            service.start(); assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            service.destroy(); assertThat(service.isRunning()).isFalse(); assertThat(interrupted).isFalse();
        } finally { release.countDown(); }
        assertThat(finished.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(calls).hasValue(1);
    }
}
