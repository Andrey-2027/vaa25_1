package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.StatementCallback;
import org.springframework.jdbc.datasource.DataSourceUtils;

/** Estimates server time from a JDBC sample and a process-local monotonic clock. */
public final class DbClock {

    private static final Duration CLOCK_DIVERGENCE = Duration.ofSeconds(2);

    private final JdbcTemplate jdbc;
    private final long staleAfterNanos;
    private final long maxRoundTripNanos;
    private final int queryTimeoutSeconds;
    private final LongSupplier nanoTime;
    private final Supplier<Instant> wallTime;
    private final AtomicBoolean sampling = new AtomicBoolean();
    private volatile State state = new State(null, null);
    // Shared by clock sampling and registry exchanges on this datasource.
    private volatile TelemetrySqlDialect dialect;

    public DbClock(DataSource dataSource, Duration staleAfter, Duration maxRoundTrip, int queryTimeoutSeconds) {
        this(dataSource, staleAfter, maxRoundTrip, queryTimeoutSeconds, System::nanoTime, Instant::now);
    }

    DbClock(DataSource dataSource, Duration staleAfter, Duration maxRoundTrip, int queryTimeoutSeconds,
            LongSupplier nanoTime, Supplier<Instant> wallTime) {
        this(new JdbcTemplate(Objects.requireNonNull(dataSource)), staleAfter, maxRoundTrip, queryTimeoutSeconds,
                nanoTime, wallTime);
    }

    DbClock(JdbcTemplate jdbc) {
        this(jdbc, Duration.ofSeconds(60), Duration.ofSeconds(2), 2, System::nanoTime, Instant::now);
    }

    private DbClock(JdbcTemplate jdbc, Duration staleAfter, Duration maxRoundTrip, int queryTimeoutSeconds,
                    LongSupplier nanoTime, Supplier<Instant> wallTime) {
        this.staleAfterNanos = staleAfter.toNanos();
        this.maxRoundTripNanos = maxRoundTrip.toNanos();
        if (staleAfterNanos <= 0 || maxRoundTripNanos <= 0 || queryTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("DbClock intervals and query timeout must be positive");
        }
        this.jdbc = Objects.requireNonNull(jdbc);
        this.queryTimeoutSeconds = queryTimeoutSeconds;
        this.nanoTime = nanoTime;
        this.wallTime = wallTime;
    }

    /**
     * Samples the database on the calling thread. Call on a background thread.
     * Concurrent attempts return false while the current attempt is in progress.
     */
    public boolean refresh() {
        return refresh(null).sample() != null;
    }

    WindowTime windowTime(int minutes) {
        Attempt attempt = refresh(minutes);
        return attempt.sample() == null ? null : new WindowTime(attempt.sample().anchor(), attempt.until());
    }

    Anchor lastAnchor() {
        Sample sample = state.sample();
        return sample == null ? null : sample.anchor();
    }

    long monotonicNanos() {
        return nanoTime.getAsLong();
    }

    /** Captures one event using only the cached sample; never performs JDBC. */
    EventTime eventTime() {
        Sample sample = state.sample();
        Instant wall = wallTime.get();
        long nanos = nanoTime.getAsLong();
        boolean synced = sample != null && nanos - sample.midpointNanos() < staleAfterNanos
                && !clocksDiverged(sample.responseWall(), wall, nanos - sample.responseNanos());
        return new EventTime(nanos, wall, synced ? sample.anchor().at(nanos) : null, synced);
    }

    private Attempt refresh(Integer minutes) {
        if (!sampling.compareAndSet(false, true)) {
            return Attempt.failed("Database time sampling is already in progress");
        }
        try {
            Attempt attempt = sample(minutes);
            remember(attempt);
            return attempt;
        } finally {
            sampling.set(false);
        }
    }

    /** Returns the cached estimate without JDBC. A stale estimate retains its original monotonic anchor. */
    public Reading reading() {
        State current = state;
        Sample sample = current.sample();
        if (sample == null) {
            return new Reading(Quality.UNKNOWN, null, null, null, null, current.lastError());
        }
        Instant localWall = wallTime.get();
        long now = nanoTime.getAsLong();
        long age = now - sample.midpointNanos();
        boolean stale = age >= staleAfterNanos
                || clocksDiverged(sample.responseWall(), localWall, now - sample.responseNanos());
        long halfRoundTrip = sample.roundTripNanos() - sample.roundTripNanos() / 2;
        return new Reading(stale ? Quality.STALE : Quality.SYNCED, sample.dbTime().plusNanos(age),
                Duration.ofNanos(age), Duration.ofNanos(sample.roundTripNanos()),
                Duration.ofNanos(halfRoundTrip).plusNanos(sample.precisionNanos()), current.lastError());
    }

    private Attempt sample(Integer minutes) {
        if (dialect != null && dialect.clock() == null) {
            return Attempt.failed(dialect.unsupportedClockReason());
        }
        try {
            StatementCallback<Attempt> action = statement -> querySample(statement, minutes);
            if (TelemetryGuard.isInsideLogging()) {
                return jdbc.execute(action);
            }
            return TelemetryGuard.insideLogging(() -> jdbc.execute(action));
        } catch (DataAccessException failure) {
            String error = failure.getClass().getSimpleName();
            if (failure.getRootCause() instanceof SQLException sql && sql.getSQLState() != null) {
                error += " (" + sql.getSQLState() + ")";
            }
            return Attempt.failed(error);
        }
    }

    synchronized TelemetrySqlDialect dialect(Connection connection) throws SQLException {
        if (dialect == null) {
            dialect = TelemetrySqlDialect.detect(connection);
        }
        return dialect;
    }

    TelemetrySqlDialect dialect() {
        TelemetrySqlDialect selected = dialect;
        return selected == null ? jdbc.execute((ConnectionCallback<TelemetrySqlDialect>) this::dialect) : selected;
    }

    private Attempt querySample(Statement statement, Integer minutes) throws SQLException {
        var selected = dialect(statement.getConnection());
        var clock = selected.clock();
        if (clock == null) {
            return Attempt.failed(selected.unsupportedClockReason());
        }
        if (minutes == null && clock.requiresAutocommit() && !statement.getConnection().getAutoCommit()) {
            return Attempt.failed(selected.product() + " clock sampling requires autocommit");
        }
        DataSourceUtils.applyTimeout(statement, jdbc.getDataSource(), queryTimeoutSeconds);
        return observe(statement, clock, minutes);
    }

    Sample registrySample(Statement statement, TelemetrySqlDialect.ClockSql clock) throws SQLException {
        Attempt observation = observe(statement, clock, null);
        if (observation.sample() == null) {
            throw new SQLTimeoutException(observation.error(), "HYT00");
        }
        return observation.sample();
    }

    void acceptRegistrySample(Sample sample) {
        remember(new Attempt(sample, null, null));
    }

    private synchronized void remember(Attempt attempt) {
        Sample previous = state.sample();
        Sample sample = attempt.sample();
        if (sample == null) {
            state = new State(previous, attempt.error());
        } else if (previous == null || sample.midpointNanos() - previous.midpointNanos() >= 0) {
            state = new State(sample, null);
        }
    }

    private Attempt observe(Statement statement, TelemetrySqlDialect.ClockSql clock, Integer minutes) throws SQLException {
        Instant requestWall = wallTime.get();
        long requestNanos = nanoTime.getAsLong();
        var values = minutes == null ? new TelemetrySqlDialect.WindowTimes(clock.read(statement), null)
                : clock.readWindow(statement, minutes);
        long responseNanos = nanoTime.getAsLong();
        Instant responseWall = wallTime.get();
        long roundTrip = responseNanos - requestNanos;
        if (roundTrip > maxRoundTripNanos) {
            return Attempt.failed("Database time round trip exceeded limit: " + Duration.ofNanos(roundTrip));
        }
        if (clocksDiverged(requestWall, responseWall, roundTrip)) {
            return Attempt.failed("Clock discontinuity during database time query");
        }
        if (values == null || values.createdAt() == null) {
            return Attempt.failed("Empty database time response");
        }
        return new Attempt(new Sample(values.createdAt(), requestNanos + roundTrip / 2, responseNanos, responseWall,
                roundTrip, clock.precisionNanos()), values.until(), null);
    }

    private static boolean clocksDiverged(Instant from, Instant to, long elapsedNanos) {
        return Duration.between(from, to).minusNanos(elapsedNanos).abs().compareTo(CLOCK_DIVERGENCE) > 0;
    }

    public enum Quality { UNKNOWN, SYNCED, STALE }

    /**
     * The error bound applies to the exchange itself. Sample age and quality describe freshness.
     * Time and sample measurements are null for UNKNOWN.
     */
    public record Reading(Quality quality, Instant time, Duration sampleAge, Duration roundTrip,
                          Duration uncertaintyAtSample, String lastError) { }

    private record State(Sample sample, String lastError) { }

    private record Attempt(Sample sample, Instant until, String error) {
        private static Attempt failed(String error) {
            return new Attempt(null, null, error);
        }
    }

    record Anchor(Instant time, long midpointNanos) {
        Instant at(long now) {
            return time.plusNanos(now - midpointNanos);
        }
    }

    record WindowTime(Anchor anchor, Instant until) { }

    /** A bounded event stamp, resolved at most once even when later samples jump. */
    static final class EventTime {
        private final long nanos;
        private final Instant wall;
        private Instant time;
        private boolean resolved;

        EventTime(long nanos, Instant wall) {
            this(nanos, wall, null, false);
        }

        private EventTime(long nanos, Instant wall, Instant time, boolean resolved) {
            this.nanos = nanos;
            this.wall = wall;
            this.time = time;
            this.resolved = resolved;
        }

        long nanos() {
            return nanos;
        }

        synchronized Instant at(Sample sample) {
            long elapsed = sample.responseNanos() - nanos;
            if (!resolved && elapsed >= 0) {
                // Wall time detects discontinuity only; it never supplies the stored absolute time.
                time = clocksDiverged(wall, sample.responseWall(), elapsed) ? null : sample.anchor().at(nanos);
                resolved = true;
            }
            return time;
        }
    }

    record Sample(Instant dbTime, long midpointNanos, long responseNanos, Instant responseWall,
                          long roundTripNanos, long precisionNanos) {
        Anchor anchor() {
            return new Anchor(dbTime, midpointNanos);
        }
    }
}
