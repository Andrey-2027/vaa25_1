package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PresenceEventTimeTest {
    private static final Instant START = Instant.parse("2026-12-11T12:00:00Z");
    private static final UUID RUN = UUID.randomUUID();
    private final DataSource source = mock(DataSource.class);
    private final AtomicLong nanos = new AtomicLong(Duration.ofSeconds(100).toNanos());
    private final AtomicReference<Instant> wall = new AtomicReference<>(START.plusSeconds(600));
    private Instant database = START;
    private final DbClock clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2,
            nanos::get, wall::get);
    private final LocalPresenceRegistry presence = new LocalPresenceRegistry(clock);
    private final UUID key = UUID.randomUUID();
    private final UUID tab = UUID.randomUUID();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishedEventsStayFixedAfterSleepAndResampling(boolean monotonicRunsDuringSleep) throws Exception {
        clock.acceptRegistrySample(sample());
        loginAndAct();
        advance(Duration.ofSeconds(2));
        presence.browserReply(key, tab);
        presence.rootStarted(key, "operation", "save", nanos.get());
        presence.rootFinished("operation", 17, false, null);
        var before = row();
        Duration sleep = Duration.ofHours(2);
        if (monotonicRunsDuringSleep) nanos.addAndGet(sleep.toNanos());
        wall.updateAndGet(value -> value.plus(sleep));
        database = database.plus(sleep);
        clock.acceptRegistrySample(sample());
        var after = row();
        assertThat(after.loginAt()).isEqualTo(before.loginAt());
        assertThat(after.lastActionAt()).isEqualTo(before.lastActionAt());
        assertThat(after.lastBrowserAt()).isEqualTo(before.lastBrowserAt());
        assertThat(details(after).path("lastCompleted").path("completedAt"))
                .isEqualTo(details(before).path("lastCompleted").path("completedAt"));
        verifyNoInteractions(source);
    }

    @Test
    void eventsBeforeFirstSampleResolveOnceOnAContinuousInterval() {
        presence.login(key, "alice", () -> true);
        presence.openTab(key, tab);
        advance(Duration.ofSeconds(2));
        presence.observedAction(key, tab);
        advance(Duration.ofSeconds(3));
        presence.browserReply(key, tab);
        var first = row();
        assertThat(first.loginAt()).isEqualTo(START);
        assertThat(first.lastActionAt()).isEqualTo(START.plusSeconds(2));
        assertThat(first.lastBrowserAt()).isEqualTo(START.plusSeconds(5));
        database = database.plusSeconds(7200);
        wall.updateAndGet(value -> value.plusSeconds(7200));
        assertThat(row()).usingRecursiveComparison().ignoringFields("operationDetails").isEqualTo(first);
        verifyNoInteractions(source);
    }

    @ParameterizedTest
    @ValueSource(longs = {-5000, -3000, 1999, 2000, 2001, 3000, 5000})
    void firstSampleUsesTheExplicitTwoSecondDiscontinuityBoundary(long correctionMillis) throws Exception {
        loginAndAct();
        wall.updateAndGet(value -> value.plusMillis(correctionMillis));
        var first = row();
        boolean unknown = Math.abs(correctionMillis) > 2000;
        assertThat(first.loginAt()).isEqualTo(unknown ? null : START);
        assertThat(first.lastActionAt()).isEqualTo(unknown ? null : START);
        assertThat(details(first).path("observed").path("action").asBoolean()).isTrue();
        assertThat(details(first).path("observed").path("browser").asBoolean()).isTrue();
        // A later matching sample must not reinterpret an already resolved UNKNOWN event.
        wall.updateAndGet(value -> value.minusMillis(correctionMillis));
        assertThat(row().loginAt()).isEqualTo(first.loginAt());
        verifyNoInteractions(source);
    }

    @Test
    void sleepBeforeFirstSampleKeepsUnknownDistinctFromNoObservedAction() throws Exception {
        loginAndAct();
        UUID untouched = UUID.randomUUID();
        presence.login(untouched, "bob", () -> true);
        wall.updateAndGet(value -> value.plusSeconds(7200));
        database = database.plusSeconds(7200);
        var publications = presence.snapshotForPublication(null, 64).sessions();
        for (var publication : publications) {
            var row = RegistryPublication.sessionRow(publication, sample(), RUN, 1);
            assertThat(row.loginAt()).isNull();
            assertThat(row.lastActionAt()).isNull();
            assertThat(details(row).path("observed").path("action").asBoolean())
                    .isEqualTo(publication.session().sessionKey().equals(key));
        }
        verifyNoInteractions(source);
    }

    @Test
    void actionAfterWakeBeforeResyncUsesTheFirstFreshSample() {
        clock.acceptRegistrySample(sample());
        loginAndAct();
        row();
        wall.updateAndGet(value -> value.plusSeconds(7200));
        database = database.plusSeconds(7200);
        presence.observedAction(key, tab);
        advance(Duration.ofSeconds(3));
        var after = row();
        assertThat(after.loginAt()).isEqualTo(START);
        assertThat(after.lastActionAt()).isEqualTo(START.plusSeconds(7200));
        verifyNoInteractions(source);
    }

    @Test
    void staleSampleDoesNotPreventResolvingANewContinuousEvent() {
        clock.acceptRegistrySample(sample());
        loginAndAct();
        advance(Duration.ofSeconds(61));
        presence.observedAction(key, tab);
        advance(Duration.ofSeconds(2));
        assertThat(row().lastActionAt()).isEqualTo(START.plusSeconds(61));
        verifyNoInteractions(source);
    }

    @Test
    void olderSampleCannotFreezeANewerEventAsUnknown() {
        var older = sample();
        advance(Duration.ofSeconds(5));
        loginAndAct();
        var publication = presence.snapshotForPublication(null, 64).sessions().getFirst();
        assertThat(RegistryPublication.sessionRow(publication, older, RUN, 1).loginAt()).isNull();
        assertThat(RegistryPublication.sessionRow(publication, sample(), RUN, 2).loginAt())
                .isEqualTo(START.plusSeconds(5));
    }

    @Test
    void capturedPublicationSurvivesALaterActionAndLogout() {
        clock.acceptRegistrySample(sample());
        loginAndAct();
        var first = presence.snapshotForPublication(null, 64).sessions().getFirst();
        advance(Duration.ofSeconds(5));
        presence.observedAction(key, tab);
        presence.logout(key);
        assertThat(RegistryPublication.sessionRow(first, sample(), RUN, 1).lastActionAt()).isEqualTo(START);
        assertThat(presence.snapshotForPublication(null, 64).sessions()).isEmpty();
    }

    private void loginAndAct() {
        presence.login(key, "alice", () -> true);
        presence.openTab(key, tab);
        presence.observedAction(key, tab);
    }

    private void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
        wall.updateAndGet(value -> value.plus(duration));
        database = database.plus(duration);
    }

    private DbClock.Sample sample() {
        return new DbClock.Sample(database, nanos.get(), nanos.get(), wall.get(), 0, 1000);
    }

    private DiagnosticRegistry.SessionSnapshot row() {
        return RegistryPublication.sessionRow(presence.snapshotForPublication(null, 64).sessions().getFirst(),
                sample(), RUN, 1);
    }

    private static JsonNode details(DiagnosticRegistry.SessionSnapshot row) throws Exception {
        return new ObjectMapper().readTree(row.operationDetails());
    }
}
