package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.function.DeploymentConfiguration;
import com.vaadin.flow.server.*;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminator;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.ipro.telemetry.api.SessionTerminationService.Command;
import org.ipro.vaadin.telemetry.VaadinSessionTerminator;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;

class VaadinSessionClosingIT {
    @Test void busyRealVaadinLockDoesNotQueueCallbacksAndPhysicalClosureOccursOnce() throws Exception {
        try (var fixture = new Fixture()) {
            var held = new CountDownLatch(1); var release = new CountDownLatch(1);
            try (var threads = Executors.newSingleThreadExecutor()) {
                var saving = threads.submit(() -> {
                    fixture.vaadin.lock();
                    try { held.countDown(); release.await(5, TimeUnit.SECONDS); }
                    finally { fixture.vaadin.unlock(); }
                    return null;
                });
                try {
                    assertThat(held.await(2, TimeUnit.SECONDS)).isTrue();
                    var attempt = fixture.terminator.begin(fixture.target);
                    for (int i = 0; i < 20; i++) assertThat(attempt.advance()).isEqualTo(SessionTerminator.Result.WAITING_LOCK);
                    assertThat(fixture.vaadin.getPendingAccessQueue()).isEmpty(); assertThat(fixture.http.isInvalid()).isFalse();
                    release.countDown(); saving.get(5, TimeUnit.SECONDS);
                    assertThat(attempt.advance()).isEqualTo(SessionTerminator.Result.CLOSED);
                    assertThat(attempt.advance()).isEqualTo(SessionTerminator.Result.CLOSED);
                    assertThat(fixture.http.isInvalid()).isTrue(); assertThat(fixture.destroyed).hasValue(1);
                    fixture.vaadin.lock();
                    try { assertThat(fixture.vaadin.getState()).isEqualTo(VaadinSessionState.CLOSED); assertThat(fixture.vaadin.getUIs()).isEmpty(); }
                    finally { fixture.vaadin.unlock(); }
                } finally { release.countDown(); }
            }
        }
    }
    @Test void changedLoginGenerationIsNotInvalidatedAndPlainHttpIsAlsoClosed() {
        try (var fixture = new Fixture()) {
            var stale = fixture.terminator.begin(fixture.target);
            SessionKeys.startInteractiveLogin(fixture.http::setAttribute);
            assertThat(stale.advance()).isEqualTo(SessionTerminator.Result.STALE);
            assertThat(fixture.http.isInvalid()).isFalse(); assertThat(fixture.destroyed).hasValue(0);
        }
        try (var fixture = new Fixture()) {
            fixture.http.removeAttribute(VaadinSession.class.getName() + ".test");
            assertThat(fixture.terminator.begin(fixture.target).advance()).isEqualTo(SessionTerminator.Result.CLOSED);
            assertThat(fixture.http.isInvalid()).isTrue();
        }
    }
    @Test void previouslyAdmittedAccessTaskRunsBeforeHttpContextIsInvalidated() {
        try (var fixture = new Fixture()) {
            var savedWithLiveContext = new java.util.concurrent.atomic.AtomicBoolean();
            fixture.vaadin.getPendingAccessQueue().add(new FutureAccess(fixture.vaadin, () -> savedWithLiveContext.set(!fixture.http.isInvalid())));
            assertThat(fixture.terminator.begin(fixture.target).advance()).isEqualTo(SessionTerminator.Result.CLOSED);
            assertThat(savedWithLiveContext).isTrue(); assertThat(fixture.destroyed).hasValue(1);
        }
    }
    private static final class Fixture implements AutoCloseable {
        final MockHttpSession http = new MockHttpSession();
        final LocalPresenceRegistry presence = new LocalPresenceRegistry();
        final HttpSessionTargets targets = new HttpSessionTargets();
        final TelemetryRunIdentity identity = new TelemetryRunIdentity("vaadin-close", TelemetryRunIdentity.Kind.DEV, "test");
        final Target target;
        final VaadinSession vaadin;
        final AtomicInteger destroyed = new AtomicInteger();
        final VaadinSessionTerminator terminator;
        Fixture() {
            SessionKeys.startInteractiveLogin(http::setAttribute); UUID key = SessionKeys.read(http::getAttribute);
            target = new Target(UUID.fromString(identity.origin().runId()), key, "alice");
            presence.login(key, "alice", () -> true); targets.register(key, "alice", http);
            var service = new TestService(); http.setAttribute("testLock", new ReentrantLock());
            vaadin = new VaadinSession(service); ((Lock) http.getAttribute("testLock")).lock();
            vaadin.refreshTransients(new WrappedHttpSession(http), service);
            http.setAttribute(VaadinSession.class.getName() + ".test", vaadin);
            try { vaadin.addSessionDestroyListener(event -> destroyed.incrementAndGet());
                var ui = new UI() { @Override public int getUIId() { return 1; } }; ui.getInternals().setSession(vaadin); vaadin.addUI(ui);
            } finally { vaadin.unlock(); }
            var clock = mock(DbClock.class); var now = Instant.now();
            when(clock.reading()).thenReturn(new DbClock.Reading(DbClock.Quality.SYNCED, now, null, null, null, null));
            presence.terminate(new Command(UUID.randomUUID(), 1, target, "operator", null, "reason", now, now.plusSeconds(180), State.PENDING, null, null, null, null), target.runId(), clock, 32);
            terminator = new VaadinSessionTerminator(targets, presence, identity);
        }
        @Override public void close() { }
    }
    private static final class TestService extends VaadinServletService {
        TestService() { super(new VaadinServlet() { @Override public jakarta.servlet.ServletContext getServletContext() { return new MockServletContext(); } }, mock(DeploymentConfiguration.class)); }
        @Override protected Lock getSessionLock(WrappedSession wrapped) { return (Lock) wrapped.getAttribute("testLock"); }
    }
}
