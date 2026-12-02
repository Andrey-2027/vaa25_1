package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.http.HttpSessionBindingEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TraceLimits;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class LocalPresenceRegistryTest {

    @Test
    void usesTheFormOfTheLastActingTabAndKeepsHeartbeatSeparate() {
        var clock = new AtomicLong(10);
        var registry = new LocalPresenceRegistry(clock::get);
        var key = UUID.randomUUID();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        registry.login(key, "alice", () -> true);
        registry.openTab(key, first);
        registry.formChanged(key, first, "list:Products");
        registry.openTab(key, second);
        registry.formChanged(key, second, "item:Order");
        clock.set(20);
        registry.browserReply(key, second);
        assertThat(registry.snapshot().sessions().getFirst().lastActionNanos()).isNull();
        assertThat(registry.snapshot().sessions().getFirst().activeForm()).isEqualTo("list:Products");
        clock.set(25);
        registry.observedAction(key, second);
        clock.set(30);
        registry.browserReply(key, first);
        var snapshot = registry.snapshot().sessions().getFirst();
        assertThat(snapshot.lastActionNanos()).isEqualTo(25);
        assertThat(snapshot.lastBrowserNanos()).isEqualTo(30);
        assertThat(snapshot.activeForm()).isEqualTo("item:Order");
        assertThat(snapshot.tabs()).containsExactlyInAnyOrder(
                new LocalPresenceRegistry.Tab(first, 30, null, "list:Products"),
                new LocalPresenceRegistry.Tab(second, 25, 25L, "item:Order"));
        registry.closeTab(key, second);
        assertThat(registry.snapshot().sessions().getFirst().activeForm()).isEqualTo("item:Order");
    }

    @Test
    void countsOnlySlowRootsAndUniqueUnexpectedOccurrencesInTheCurrentLogin() {
        var clock = new AtomicLong(TimeUnit.MINUTES.toNanos(1));
        var registry = new LocalPresenceRegistry(clock::get);
        var key = UUID.randomUUID();
        registry.login(key, "alice", () -> true);
        var measured = new OperationContext(new TelemetryRunIdentity("test", TelemetryRunIdentity.Kind.DEV, null),
                new PerfCounterStore(60, 10, 100, 1), () -> "alice", operation -> { },
                10, TraceLimits.DEFAULT, false, registry);
        try (var session = SessionKeys.bind(key);
             var request = org.ipro.telemetry.api.ErrorOccurrences.openRequest("test")) {
            var operation = measured.beginFrame("request");
            var nested = measured.beginFrame("child");
            measured.endFrame(nested, TimeUnit.MILLISECONDS.toNanos(100), null);
            var failure = new IllegalStateException("unexpected");
            measured.endFrame(operation, TimeUnit.MILLISECONDS.toNanos(10), failure);
            var duplicate = org.ipro.telemetry.api.ErrorOccurrences.identify(failure, "test");
            registry.unexpectedError(key, duplicate.occurrenceId());

            Frame denied = measured.beginFrame("denied");
            measured.endFrame(denied, 0, new org.springframework.security.access.AccessDeniedException("denied"));
            try (var action = measured.beginOperation("fast-action")) {
                measured.endFrame(measured.currentFrame(), TimeUnit.MILLISECONDS.toNanos(20), null);
            }
        }
        assertThat(registry.snapshot().sessions().getFirst().counters())
                .isEqualTo(new LocalPresenceRegistry.Counters(1L, 1L, false));
        clock.addAndGet(TimeUnit.MINUTES.toNanos(14));
        assertThat(registry.snapshot().sessions().getFirst().counters().errorCount15m()).isEqualTo(1);
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        assertThat(registry.snapshot().sessions().getFirst().counters())
                .isEqualTo(new LocalPresenceRegistry.Counters(0L, 0L, false));
        registry.unexpectedError(key, UUID.randomUUID().toString());
        registry.logout(key);
        registry.login(UUID.randomUUID(), "alice", () -> true);
        assertThat(registry.snapshot().sessions().getFirst().counters().errorCount15m()).isZero();
    }

    @Test
    void signalsIncompleteErrorCountOnDeduplicationLimitAndUnknownWhenDisabled() {
        var clock = new AtomicLong(TimeUnit.MINUTES.toNanos(1));
        var registry = new LocalPresenceRegistry(clock::get);
        var key = UUID.randomUUID();
        registry.login(key, "alice", () -> true);
        for (int i = 0; i < 1025; i++) registry.unexpectedError(key, new UUID(0, i).toString());
        registry.unexpectedError(key, new UUID(0, 0).toString());
        assertThat(registry.snapshot().sessions().getFirst().counters())
                .isEqualTo(new LocalPresenceRegistry.Counters(0L, 1024L, true));
        clock.addAndGet(TimeUnit.MINUTES.toNanos(15));
        assertThat(registry.snapshot().sessions().getFirst().counters().errorsLimited()).isFalse();
        boolean enabled = TelemetryGuard.isEnabled();
        try {
            TelemetryGuard.setEnabled(false);
            assertThat(registry.snapshot().sessions().getFirst().counters())
                    .isEqualTo(new LocalPresenceRegistry.Counters(null, null, false));
        } finally {
            TelemetryGuard.setEnabled(enabled);
        }
    }

    @Test
    void tabsHaveIndependentRepliesAndDoNotReturnAfterDetachOrLogout() {
        var clock = new AtomicLong(10);
        var registry = new LocalPresenceRegistry(clock::get);
        var session = UUID.randomUUID();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        assertThat(registry.openTab(session, first)).isFalse();
        registry.login(session, "alice", () -> true);
        assertThat(registry.openTab(session, first)).isTrue();
        clock.set(20);
        assertThat(registry.openTab(session, first)).isFalse();
        assertThat(registry.openTab(session, second)).isTrue();
        clock.set(30);
        registry.browserReply(session, first);
        var active = registry.snapshot().sessions().getFirst();
        assertThat(active.loginNanos()).isEqualTo(10);
        assertThat(active.lastBrowserNanos()).isEqualTo(30);
        assertThat(active.tabs()).containsExactlyInAnyOrder(
                new LocalPresenceRegistry.Tab(first, 30), new LocalPresenceRegistry.Tab(second, 20));
        assertThatThrownBy(() -> active.tabs().clear()).isInstanceOf(UnsupportedOperationException.class);

        registry.closeTab(session, first);
        clock.set(40);
        registry.browserReply(session, first);
        assertThat(registry.snapshot().sessions().getFirst().lastBrowserNanos()).isEqualTo(30);
        assertThat(registry.snapshot().sessions().getFirst().tabs())
                .containsExactly(new LocalPresenceRegistry.Tab(second, 20));
        registry.logout(session);
        registry.browserReply(session, second);
        assertThat(registry.openTab(session, second)).isFalse();
        assertThat(registry.snapshot().sessions()).isEmpty();
    }

    @Test
    void parallelRootsShareTheSessionWithoutOverwritingAndFinishEvenWhenTheSinkThrows() throws Exception {
        var registry = new LocalPresenceRegistry();
        var session = UUID.randomUUID();
        registry.login(session, "alice", () -> true);
        var measured = new OperationContext(new TelemetryRunIdentity("test", TelemetryRunIdentity.Kind.DEV, null),
                new PerfCounterStore(60), () -> "alice", operation -> {
                    if (operation.getName().equals("fail")) throw new IllegalStateException("sink");
                }, 10, TraceLimits.DEFAULT, false, registry);
        var started = new CountDownLatch(7);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(7)) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            try {
                for (int index = 0; index < 7; index++) {
                    tasks.add(pool.submit(() -> {
                        try (var binding = SessionKeys.bind(session);
                             var operation = measured.beginOperation("same-operation");
                             var nested = measured.beginMeasure("nested", null)) {
                            started.countDown();
                            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("test barrier");
                        }
                        return null;
                    }));
                }
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                var live = registry.snapshot().sessions().getFirst().running();
                assertThat(live.total()).isEqualTo(7);
                assertThat(live.items()).hasSize(5).extracting(LocalPresenceRegistry.RunningOperation::operationId)
                        .doesNotHaveDuplicates();
                assertThat(live.items()).extracting(LocalPresenceRegistry.RunningOperation::label)
                        .containsOnly("same-operation");
                assertThat(registry.snapshot().instanceOperations().total()).isZero();
                registry.logout(session);
                assertThat(registry.snapshot().sessions()).isEmpty();
                assertThat(registry.snapshot().instanceOperations().total()).isEqualTo(7);
            } finally {
                release.countDown();
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
            assertThat(pool.submit(SessionKeys::current).get(10, TimeUnit.SECONDS)).isNull();
        }
        assertThat(registry.snapshot().instanceOperations().total()).isZero();
        registry.login(session, "alice", () -> true);
        try (var binding = SessionKeys.bind(session)) {
            assertThatThrownBy(() -> {
                try (var operation = measured.beginOperation("fail")) {
                    operation.fail(new IllegalArgumentException("business failure"));
                }
            }).hasMessage("sink");
        }
        var ended = registry.snapshot().sessions().getFirst();
        assertThat(ended.running().total()).isZero();
        assertThat(ended.lastCompleted().label()).isEqualTo("fail");
        assertThat(measured.currentOperation()).isNull();
    }

    @Test
    void servletAttributeReplacementAndRemovalKeepOnlyCurrentAuthenticatedLogins() {
        var registry = new LocalPresenceRegistry();
        var lifecycle = new HttpSessionPresenceListener(registry);
        var previousContext = SecurityContextHolder.getContext();
        var previousRequest = RequestContextHolder.getRequestAttributes();
        var request = new MockHttpServletRequest();
        var session = request.getSession();
        var authContext = SecurityContextHolder.createEmptyContext();
        authContext.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of()));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, authContext);
        SecurityContextHolder.setContext(authContext);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            for (int i = 0; i < 500; i++) {
                SessionKeys.startInteractiveLogin((name, value) -> {
                    session.setAttribute(name, value);
                    lifecycle.attributeAdded(new HttpSessionBindingEvent(session, name, value));
                    lifecycle.attributeAdded(new HttpSessionBindingEvent(session, name, value));
                    var key = (UUID) value;
                    assertThat(registry.snapshot().sessions()).hasSize(1);
                    assertThat(registry.openTab(key, UUID.randomUUID())).isTrue();
                    SessionKeys.startInteractiveLogin((nextName, next) -> {
                        session.setAttribute(nextName, next);
                        lifecycle.attributeReplaced(new HttpSessionBindingEvent(session, name, value));
                        assertThat(registry.snapshot().sessions()).extracting(LocalPresenceRegistry.Session::sessionKey)
                                .containsExactly((UUID) next);
                        session.removeAttribute(nextName);
                        lifecycle.attributeRemoved(new HttpSessionBindingEvent(session, nextName, next));
                        lifecycle.attributeAdded(new HttpSessionBindingEvent(session, nextName, next));
                    });
                });
                assertThat(registry.snapshot().sessions()).isEmpty();
            }
        } finally {
            RequestContextHolder.setRequestAttributes(previousRequest);
            SecurityContextHolder.setContext(previousContext);
        }
    }

    @Test
    void snapshotUsesMonotonicElapsedTimeAndRetainsOnlyBoundedLabels() {
        var registry = new LocalPresenceRegistry(() -> 1_000);
        registry.rootStarted(UUID.randomUUID(), "one", "read?token=synthetic", 900);
        registry.rootStarted(null, "two", "a".repeat(300), 950);
        var active = registry.snapshot().instanceOperations();
        assertThat(active.total()).isEqualTo(2);
        assertThat(active.items()).containsExactly(
                new LocalPresenceRegistry.RunningOperation("one", "operation", 100),
                new LocalPresenceRegistry.RunningOperation("two", "a".repeat(128), 50));
    }
}
