package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.ipro.telemetry.core.DbClock.Quality;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

class DbClockTest {

    private static final Instant DB_TIME = Instant.parse("2026-11-28T12:00:00Z");
    private static final String SQL = "SELECT clock_timestamp()";

    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
    private final Statement statement = mock(Statement.class);
    private final ResultSet result = mock(ResultSet.class);
    private final AtomicLong ticks = new AtomicLong();
    private final AtomicReference<Instant> wall = new AtomicReference<>(DB_TIME.plusSeconds(600));
    private final DbClock clock = new DbClock(dataSource, Duration.ofSeconds(60), Duration.ofSeconds(2), 2,
            ticks::get, wall::get);

    @BeforeEach
    void connect() throws SQLException {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(metadata.getDatabaseProductVersion()).thenReturn("17.10");
        when(statement.executeQuery(SQL)).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getObject(1, OffsetDateTime.class)).thenReturn(DB_TIME.atOffset(ZoneOffset.ofHours(3)));
    }

    @Test
    void readingBeforeAFirstSampleIsUnknownAndDoesNotRequestAConnection() {
        assertThat(clock.reading()).isEqualTo(new DbClock.Reading(Quality.UNKNOWN, null, null, null, null, null));
        verifyNoInteractions(dataSource);
    }

    @Test
    void estimatesFromTheMidpointAndExcludesConnectionAcquisitionFromTheRoundTrip() throws SQLException {
        when(dataSource.getConnection()).thenAnswer(invocation -> {
            advance(Duration.ofSeconds(3));
            return connection;
        });
        when(statement.executeQuery(SQL)).thenAnswer(invocation -> {
            assertThat(TelemetryGuard.isInsideLogging()).isTrue();
            advance(Duration.ofNanos(11));
            return result;
        });

        assertThat(clock.refresh()).isTrue();
        var reading = clock.reading();
        assertThat(reading.quality()).isEqualTo(Quality.SYNCED);
        assertThat(reading.roundTrip()).isEqualTo(Duration.ofNanos(11));
        assertThat(reading.sampleAge()).isEqualTo(Duration.ofNanos(6));
        assertThat(reading.uncertaintyAtSample()).isEqualTo(Duration.ofNanos(1_006));
        assertThat(reading.time()).isEqualTo(DB_TIME.plusNanos(6));
        verify(statement).setQueryTimeout(2);
        verify(statement).close();
        verify(connection).close();
        advance(Duration.ofSeconds(4));
        assertThat(clock.reading().time()).isEqualTo(reading.time().plusSeconds(4));
    }

    @Test
    void startupFailureRemainsUnknownAndIsClearedByRecovery() throws SQLException {
        when(dataSource.getConnection())
                .thenThrow(new SQLException("details may contain credentials", "08006"))
                .thenReturn(connection);
        assertThat(clock.refresh()).isFalse();
        var unavailable = clock.reading();
        assertThat(unavailable.quality()).isEqualTo(Quality.UNKNOWN);
        assertThat(unavailable.time()).isNull();
        assertThat(unavailable.lastError()).contains("08006").doesNotContain("credentials");
        assertThat(clock.refresh()).isTrue();
        assertThat(clock.reading().quality()).isEqualTo(Quality.SYNCED);
        assertThat(clock.reading().lastError()).isNull();
    }

    @Test
    void retriesMetadataAfterFailureAndKeepsTheSuccessfulSelection() throws SQLException {
        when(metadata.getDatabaseProductName())
                .thenThrow(new SQLException("metadata unavailable", "08006"))
                .thenReturn("PostgreSQL");

        assertThat(clock.refresh()).isFalse();
        assertThat(clock.reading().lastError()).contains("08006");
        assertThat(clock.refresh()).isTrue();
        assertThat(clock.refresh()).isTrue();
        verify(metadata, times(2)).getDatabaseProductName();
        verify(metadata).getDatabaseProductVersion();
        verify(statement, times(2)).executeQuery(SQL);
    }

    @Test
    void h2NormalizesTheOffsetAndSamplesOnlyInAutocommit() throws SQLException {
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(connection.getAutoCommit()).thenReturn(false, true);
        when(statement.executeQuery("SELECT CURRENT_TIMESTAMP(6)")).thenReturn(result);

        assertThat(clock.refresh()).isFalse();
        assertThat(clock.reading().lastError()).contains("H2", "autocommit");
        assertThat(clock.refresh()).isTrue();
        assertThat(clock.reading().time()).isEqualTo(DB_TIME);
        assertThat(clock.reading().uncertaintyAtSample()).isEqualTo(Duration.ofNanos(1_000));
        verify(metadata).getDatabaseProductName();
        verify(statement).executeQuery("SELECT CURRENT_TIMESTAMP(6)");
        verify(statement, never()).executeQuery(SQL);
    }

    @Test
    void retentionAndClockShareTheSameDatabaseSelection() throws SQLException {
        var lease = new RetentionJobLease(new JdbcTemplate(dataSource), "run", 60, clock);

        assertThat(lease.now()).isEqualTo(DB_TIME);
        assertThat(clock.refresh()).isTrue();
        assertThat(clock.reading().time()).isEqualTo(DB_TIME);
        verify(metadata).getDatabaseProductName();
        verify(metadata).getDatabaseProductVersion();
        verify(statement, times(2)).executeQuery(SQL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Microsoft SQL Server", "Unknown database"})
    void anUnsupportedProductIsReportedWithoutIssuingSql(String product) throws SQLException {
        when(metadata.getDatabaseProductName()).thenReturn(product);
        when(metadata.getDatabaseProductVersion()).thenReturn("1.2.3");

        assertThat(clock.refresh()).isFalse();
        assertThat(clock.refresh()).isFalse();
        var reading = clock.reading();
        assertThat(reading.quality()).isEqualTo(Quality.UNKNOWN);
        assertThat(reading.lastError()).contains(product, "1.2.3");
        var lease = new RetentionJobLease(new JdbcTemplate(dataSource), "run", 60, clock);
        assertThatThrownBy(() -> lease.tryAcquire(RetentionPurgeJob.TRACE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(product);
        var dialect = clock.dialect();
        assertThatThrownBy(dialect::requireTraceWindows)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(product);
        assertThatThrownBy(dialect::requireSessionCommands)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(product);
        assertThatThrownBy(dialect::traceEvidenceIdentity)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(product);
        assertThatThrownBy(() -> dialect.requireRegistry(true))
                .isInstanceOf(SQLException.class).hasMessageContaining(product);
        verify(dataSource).getConnection();
        verify(metadata).getDatabaseProductName();
        verify(statement, never()).executeQuery(anyString());
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void slowExchangeKeepsThePreviousSampleUntilItAgesOut() throws SQLException {
        assertThat(clock.refresh()).isTrue();
        when(statement.executeQuery(SQL)).thenAnswer(invocation -> {
            advance(Duration.ofSeconds(3));
            return result;
        });
        assertThat(clock.refresh()).isFalse();
        var delayed = clock.reading();
        assertThat(delayed.lastError()).contains("PT3S");
        assertThat(delayed.roundTrip()).isEqualTo(Duration.ZERO);
        assertThat(delayed.time()).isEqualTo(DB_TIME.plusSeconds(3));
        assertThat(delayed.quality()).isEqualTo(Quality.SYNCED);
        advance(Duration.ofSeconds(57));
        assertThat(clock.reading().quality()).isEqualTo(Quality.STALE);
        assertThat(clock.reading().sampleAge()).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void wallClockChangesOnlyInvalidateTheEstimateAndFreshSamplesRestoreQuality() throws SQLException {
        wall.set(DB_TIME.minusSeconds(600));
        assertThat(clock.refresh()).isTrue();
        assertThat(clock.reading().time()).isEqualTo(DB_TIME);

        // Simulate sleep during which the wall clock advanced and the monotonic clock paused.
        wall.updateAndGet(time -> time.plusSeconds(300));
        assertThat(clock.reading().quality()).isEqualTo(Quality.STALE);
        assertThat(clock.reading().time()).isEqualTo(DB_TIME);
        when(result.getObject(1, OffsetDateTime.class)).thenReturn(DB_TIME.plusSeconds(300).atOffset(ZoneOffset.UTC));
        assertThat(clock.refresh()).isTrue();
        assertThat(clock.reading().quality()).isEqualTo(Quality.SYNCED);

        wall.updateAndGet(time -> time.minusSeconds(3600));
        advance(Duration.ofSeconds(1));
        assertThat(clock.reading().quality()).isEqualTo(Quality.STALE);
        assertThat(clock.reading().time()).isEqualTo(DB_TIME.plusSeconds(301));
        assertThat(clock.refresh()).isTrue();
        wall.updateAndGet(time -> time.plusSeconds(3600));
        assertThat(clock.reading().quality()).isEqualTo(Quality.STALE);
        assertThat(clock.reading().time()).isEqualTo(DB_TIME.plusSeconds(300));
    }

    @Test
    void discardsAnExchangeInterruptedByAWallClockDiscontinuity() throws SQLException {
        when(statement.executeQuery(SQL)).thenAnswer(invocation -> {
            wall.updateAndGet(time -> time.plusSeconds(60));
            return result;
        });
        assertThat(clock.refresh()).isFalse();
        assertThat(clock.reading().quality()).isEqualTo(Quality.UNKNOWN);
        assertThat(clock.reading().lastError()).contains("discontinuity");
    }

    @Test
    void readingAndConcurrentRefreshDoNotWaitForAnOngoingQuery() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(statement.executeQuery(SQL)).thenAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return result;
        });

        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(clock::refresh);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(clock.reading().quality()).isEqualTo(Quality.UNKNOWN);
                assertThat(clock.refresh()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(pending.get(5, TimeUnit.SECONDS)).isTrue();
        }
        verify(statement).executeQuery(SQL);
    }

    private void advance(Duration elapsed) {
        ticks.addAndGet(elapsed.toNanos());
        wall.updateAndGet(time -> time.plus(elapsed));
    }
}
