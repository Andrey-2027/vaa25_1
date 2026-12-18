package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.Window;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class TraceApplicationStateTest {
    private static final Instant BASE = Instant.parse("2026-12-12T10:00:00Z");
    private final DataSource source = mock(DataSource.class);
    private final DbClock clock = mock(DbClock.class);
    private final AtomicLong nanos = new AtomicLong();
    private final AtomicReference<Instant> wall = new AtomicReference<>(BASE);
    private final LocalPresenceRegistry presence = new LocalPresenceRegistry(nanos::get, wall::get);
    private final UUID run = UUID.fromString(Operation.defaultOrigin().runId()), key = UUID.randomUUID();
    private final AddressedTraceWindows windows;
    TraceApplicationStateTest() {
        when(clock.monotonicNanos()).thenAnswer(call -> nanos.get());
        when(clock.eventTime()).thenAnswer(call -> new DbClock.EventTime(nanos.get(), wall.get()));
        windows = new AddressedTraceWindows(new JdbcTemplate(source), clock, presence);
        presence.login(key, "alice", () -> true);
    }
    @Test void heartbeatSamplesAndRepeatedCacheApplicationDoNotMoveTheApplicationTime() {
        advance(2); var first = user(300);
        windows.apply(List.of(first), anchor(), 0);
        var application = windows.applications(run).get(key);
        advance(1);
        assertThat(application.at().at(sample())).isEqualTo(BASE.plusSeconds(2));
        advance(10); windows.apply(List.of(first), anchor(), 0);
        assertThat(windows.applications(run).get(key).at()).isSameAs(application.at());
        assertThat(application.at().at(sample())).isEqualTo(BASE.plusSeconds(2));
        verifyNoInteractions(source);
    }
    @Test void rejectedRevisionDoesNotAcknowledgeTheReceivedWindow() {
        var first = user(300); windows.apply(List.of(first), anchor(), 0);
        var before = windows.applications(run).get(key);
        advance(1); windows.apply(List.of(user(300)), anchor(), 1);
        assertThat(windows.applications(run).get(key)).isEqualTo(before);
        verifyNoInteractions(source);
    }
    @Test void discontinuousUnknownMomentStaysUnknownWhileIdentityAndDeadlineStayExact() {
        var first = user(300); windows.apply(List.of(first), anchor(), 0);
        var application = windows.applications(run).get(key);
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(1)); wall.set(BASE.plusSeconds(3600));
        assertThat(application.at().at(sample())).isNull();
        wall.set(BASE.plusSeconds(1));
        assertThat(application.at().at(sample())).isNull();
        assertThat(application.windowId()).isEqualTo(first.windowId());
        assertThat(application.until()).isEqualTo(first.traceUntil());
    }
    @Test void expiryFallsBackAndClearsWithoutInventingAnApplicationTimestamp() {
        var all = new Window(Scope.all(), UUID.randomUUID(), BASE.plusSeconds(600), BASE, "admin");
        var user = user(300);
        var session = new Window(Scope.session(run,key,"alice"), UUID.randomUUID(), BASE.plusSeconds(60), BASE, "admin");
        windows.apply(List.of(all,user,session), anchor(), 0);
        assertThat(windows.applications(run).get(key).windowId()).isEqualTo(session.windowId());
        advance(61);
        assertThat(windows.applications(run).get(key).windowId()).isEqualTo(user.windowId());
        assertThat(windows.applications(run).get(key).at()).isNull();
        advance(240);
        assertThat(windows.applications(run).get(key).windowId()).isEqualTo(all.windowId());
        advance(300);
        assertThat(windows.applications(run).get(key).windowId()).isNull();
        assertThat(windows.applications(run).get(key).until()).isNull();
        presence.logout(key);
        assertThat(windows.applications(run)).isEmpty();
    }
    @Test void newLoginUsesItsOwnApplicationBoundaryInsteadOfFirstPublication() {
        var first = user(300); windows.apply(List.of(first), anchor(), 0);
        advance(5); UUID other = UUID.randomUUID(); presence.login(other, "alice", () -> true);
        advance(3); var application = windows.applications(run).get(other);
        assertThat(application.windowId()).isEqualTo(first.windowId());
        assertThat(application.at().at(sample())).isEqualTo(BASE.plusSeconds(5));
    }
    private Window user(int seconds) { return new Window(Scope.user("alice"), UUID.randomUUID(), BASE.plusSeconds(seconds), BASE, "admin"); }
    private void advance(int seconds) { nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds)); wall.updateAndGet(value -> value.plusSeconds(seconds)); }
    private DbClock.Anchor anchor() { return new DbClock.Anchor(wall.get(), nanos.get()); }
    private DbClock.Sample sample() { return new DbClock.Sample(wall.get(), nanos.get(), nanos.get(), wall.get(), 0, 1000); }
}
