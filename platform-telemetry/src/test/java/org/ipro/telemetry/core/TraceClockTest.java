package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.OffsetDateTime;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TraceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

class TraceClockTest {
    private static final Instant DB_START = Instant.parse("2026-11-28T12:00:00Z");

    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
    private final Statement statement = mock(Statement.class);
    private final PreparedStatement timeQuery = mock(PreparedStatement.class);
    private final PreparedStatement delete = mock(PreparedStatement.class);
    private final PreparedStatement insert = mock(PreparedStatement.class);
    private final AtomicLong tick = new AtomicLong();
    private final AtomicReference<Instant> wall = new AtomicReference<>(DB_START.plusSeconds(600));
    private final AtomicReference<Instant> database = new AtomicReference<>(DB_START);
    private final AtomicInteger minutes = new AtomicInteger();
    private final AtomicReference<EventSink> sink = new AtomicReference<>(mock(EventSink.class));
    private final DbClock clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2,
            tick::get, wall::get);
    private final TraceServiceImpl trace = new TraceServiceImpl(new JdbcTemplate(source), sink::get, true, clock);

    @BeforeEach
    void configureJdbc() throws SQLException {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated("operator",null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(metadata.getDatabaseProductVersion()).thenReturn("17.10");
        when(statement.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(startsWith("SELECT db_time,"))).thenReturn(timeQuery);
        when(connection.prepareStatement(startsWith("DELETE FROM trace_settings"))).thenReturn(delete);
        when(connection.prepareStatement(startsWith("INSERT INTO trace_settings"))).thenReturn(insert);
        org.mockito.Mockito.doAnswer(call -> {
            minutes.set(call.getArgument(1));
            return null;
        }).when(timeQuery).setInt(eq(1), org.mockito.ArgumentMatchers.anyInt());
        when(timeQuery.executeQuery()).thenAnswer(call -> {
            Instant now = database.get();
            return timeRow(now, now.plusSeconds(60L * minutes.get()));
        });
        when(statement.executeQuery("SELECT clock_timestamp()")).thenAnswer(call -> timeRow(database.get(), null));
    }

    @org.junit.jupiter.api.AfterEach void clearSecurity(){org.springframework.security.core.context.SecurityContextHolder.clearContext();}

    @Test
    void createsUserAndAllFromDatabaseTimeAndExpiresByTheMonotonicClock() throws SQLException {
        trace.startTrace("alice", 5);
        trace.startTraceForAll(2);
        assertThat(trace.isTraceActive("bob")).isTrue();
        verify(insert, times(2)).setObject(3, DB_START.atOffset(ZoneOffset.UTC));
        verify(insert).setObject(2, DB_START.plusSeconds(300).atOffset(ZoneOffset.UTC));
        verify(insert).setObject(2, DB_START.plusSeconds(120).atOffset(ZoneOffset.UTC));

        wall.updateAndGet(now -> now.plusSeconds(3600));
        advance(119);
        assertThat(trace.isTraceActive("bob")).isTrue();
        wall.updateAndGet(now -> now.minusSeconds(7200));
        advance(1);
        assertThat(trace.isTraceActive("bob")).isFalse();
        assertThat(trace.isTraceActive("alice")).isTrue();
        advance(180);
        assertThat(trace.activeTraces()).isEmpty();
        verify(source, times(2)).getConnection();
    }

    @Test
    void restoresOnlyLiveWindowsDespiteLocalClockOffsetAndRetriesWithoutAnInitialSample() throws SQLException {
        wall.set(DB_START.minusSeconds(600));
        when(statement.executeQuery(startsWith("SELECT user_id"))).thenAnswer(call -> storedRows());
        when(statement.executeQuery("SELECT clock_timestamp()"))
                .thenThrow(new SQLException("offline", "08006"))
                .thenAnswer(call -> timeRow(database.get(), null));

        trace.loadFromDatabase(null);
        assertThat(trace.activeTraces()).isEmpty();
        trace.refreshTraceClock();
        assertThat(trace.activeTraces()).containsExactly(new TraceService.TraceWindow("live", DB_START.plusSeconds(60)));
        advance(60);
        assertThat(trace.activeTraces()).isEmpty();
    }

    @Test
    void suspendedJvmUsesTheNewDatabaseSampleAndBackwardResyncCannotExtendAWindow() {
        trace.startTrace("alice", 5);
        wall.updateAndGet(now -> now.plusSeconds(240));
        database.set(DB_START.plusSeconds(240));
        trace.refreshTraceClock();
        assertThat(trace.isTraceActive("alice")).isTrue();

        advance(1);
        database.set(DB_START.plusSeconds(100));
        trace.refreshTraceClock();
        advance(59);
        assertThat(trace.isTraceActive("alice")).isFalse();
    }

    @Test
    void scheduledRefreshSkipsJdbcOnceTheLastLocalWindowExpires() throws SQLException {
        trace.startTrace("alice", 1);
        advance(60);
        trace.refreshTraceClock();
        verify(statement, never()).executeQuery("SELECT clock_timestamp()");
        assertThat(trace.activeTraces()).isEmpty();
    }

    @Test
    void lossOfDatabaseTimeKeepsTheExistingDeadlineAndRejectsANewStartBeforeChangingRows() throws SQLException {
        trace.startTrace("alice", 1);
        when(timeQuery.executeQuery()).thenThrow(new SQLException("offline", "08006"));
        when(statement.executeQuery("SELECT clock_timestamp()")).thenThrow(new SQLException("offline", "08006"));
        advance(30);
        trace.refreshTraceClock();

        assertThatThrownBy(() -> trace.startTrace("alice", 10))
                .isInstanceOfSatisfying(TraceService.StartUnavailableException.class, failure ->
                        assertThat(failure.availability()).isEqualTo(TraceService.StartAvailability.DATABASE_TIME_UNAVAILABLE));
        verify(delete).executeUpdate();
        verify(insert).executeUpdate();
        assertThat(trace.isTraceActive("alice")).isTrue();
        advance(30);
        assertThat(trace.isTraceActive("alice")).isFalse();
    }

    @Test
    void rollsBackFailedReplacementAndRetainsOldWindowInTheCache() throws SQLException {
        trace.startTrace("alice", 2);
        when(insert.executeUpdate()).thenThrow(new SQLException("write rejected", "23514"));
        assertThatThrownBy(() -> trace.startTrace("alice", 3)).isInstanceOf(DataAccessException.class);
        verify(connection).rollback();
        assertThat(trace.activeTraces()).containsExactly(new TraceService.TraceWindow("alice", DB_START.plusSeconds(120)));
    }

    @Test
    void recordingCanBecomeUnavailableWithoutChangingAnExistingWindowOrBlockingStop() throws SQLException {
        trace.startTrace("alice", 2);
        sink.set(NoopEventSink.INSTANCE);
        assertThatThrownBy(() -> trace.startTraceForAll(2)).isInstanceOf(TraceService.StartUnavailableException.class);
        assertThat(trace.isTraceActive("alice")).isTrue();
        trace.stopTrace("alice");
        assertThat(trace.isTraceActive("alice")).isFalse();
        verify(timeQuery).executeQuery();
        verify(statement, never()).executeQuery("SELECT clock_timestamp()");
    }

    @Test
    void registrySnapshotReplacesTheWholeCacheWithoutExtendingAnUnchangedDeadline() {
        var all = new TraceService.TraceWindow(TraceService.ALL_USERS, DB_START.plusSeconds(60));
        var alice = new TraceService.TraceWindow("alice", DB_START.plusSeconds(120));
        long revision = trace.localWindowRevision();
        trace.applyRegistryWindows(List.of(all, alice), new DbClock.Anchor(DB_START, tick.get()), revision);
        assertThat(trace.isTraceActive("bob")).isTrue();
        advance(30);
        trace.applyRegistryWindows(List.of(all), new DbClock.Anchor(DB_START, tick.get()), revision);
        assertThat(trace.activeTraces()).containsExactly(all);

        advance(30);
        assertThat(trace.isTraceActive("bob")).isFalse();
        trace.applyRegistryWindows(List.of(all), new DbClock.Anchor(DB_START, tick.get()), revision);
        assertThat(trace.activeTraces()).isEmpty();
    }

    @Test
    void staleRegistryReadCannotUndoLocalStartOrStop() {
        var anchor = new DbClock.Anchor(DB_START, tick.get());
        long beforeStart = trace.localWindowRevision();
        trace.startTrace("alice", 2);
        trace.applyRegistryWindows(List.of(), anchor, beforeStart);
        assertThat(trace.isTraceActive("alice")).isTrue();

        long beforeStop = trace.localWindowRevision();
        trace.stopTrace("alice");
        var alice = new TraceService.TraceWindow("alice", DB_START.plusSeconds(120));
        trace.applyRegistryWindows(List.of(alice), anchor, beforeStop);
        assertThat(trace.isTraceActive("alice")).isFalse();
    }

    private void advance(long seconds) {
        tick.addAndGet(Duration.ofSeconds(seconds).toNanos());
        wall.updateAndGet(now -> now.plusSeconds(seconds));
    }

    private ResultSet storedRows() throws SQLException {
        var row = mock(ResultSet.class);
        when(row.next()).thenReturn(true, true, true, true, false);
        when(row.getString("user_id")).thenReturn("expired", "live", "live", "live");
        when(row.getTimestamp(eq("trace_until"), any(Calendar.class))).thenReturn(
                Timestamp.from(DB_START.minusSeconds(1)), Timestamp.from(DB_START.minusSeconds(2)),
                Timestamp.from(DB_START.plusSeconds(120)), Timestamp.from(DB_START.plusSeconds(60)));
        return row;
    }

    private static ResultSet timeRow(Instant now, Instant until) throws SQLException {
        var row = mock(ResultSet.class);
        when(row.next()).thenReturn(true, false);
        when(row.getObject(1, OffsetDateTime.class)).thenReturn(now.atOffset(ZoneOffset.ofHours(3)));
        if (until != null) {
            when(row.getObject(2, OffsetDateTime.class)).thenReturn(until.atOffset(ZoneOffset.ofHours(3)));
        }
        return row;
    }
}
