package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import javax.sql.DataSource;

import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.telemetry.api.TelemetryEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Реализация {@link EventSink}: bounded очередь + writer-поток с батчевым
 * JDBC-персистом в operation_log / perf_stats.
 * <p>
 * {@link #accept}/{@link #acceptStats} — fire-and-forget: offer() без блокировки,
 * при переполнении событие дропается (счётчик + WARN с троттлингом).
 * {@link #acceptDurable} — синхронная запись с подтверждением (SECURITY).
 * <p>
 * Self-observation: writer ловит все исключения, считает упавшие батчи и
 * держит последнюю ошибку — состояние видно через {@link #getState()}.
 */
public final class AsyncEventSink implements EventSink, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.sink");
    private static final int BATCH_SIZE = 100;
    static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(5);
    private static final long DROP_WARN_INTERVAL_MS = 30_000;

    private static final String EVENT_SQL = """
            INSERT INTO operation_log
                (event_type, level, started_at, duration_ms, trace_id, user_id, session_id,
                 operation, entity, entity_id, sql_count, sql_total_ms, n1, error_message, payload, diagnostic_code,
                 operation_id, occurrence_id, occurred_at, instance_id, run_id, build,
                 fingerprint_version, fingerprint, fingerprint_limited)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String STATS_SQL = """
            INSERT INTO perf_stats
                (stat_key, window_start, count, total_ms, avg_ms, min_ms, max_ms, p95_ms,
                 metrics_version, metric_scope, threshold_ms, slow_count, error_count, own_total_ms,
                 window_end, partial_window, instance_id, run_id, build)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String WINDOW_EVENT_SQL = """
            INSERT INTO operation_log
                (event_type, level, started_at, duration_ms, trace_id, user_id, session_id,
                 operation, entity, entity_id, sql_count, sql_total_ms, n1, error_message, payload, diagnostic_code,
                 operation_id, occurrence_id, occurred_at, instance_id, run_id, build,
                 fingerprint_version, fingerprint, fingerprint_limited, trace_window_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String POSTGRES_CHANGE_SQL = """
            INSERT INTO entity_change_log
                (changed_at, change_type, entity, entity_id, user_id, trace_id, field_count, payload, record_code, record_name, payload_version, operation_id, instance_id, run_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?)
            """;

    private static final String H2_CHANGE_SQL = """
            INSERT INTO entity_change_log
                (changed_at, change_type, entity, entity_id, user_id, trace_id, field_count, payload, record_code, record_name, payload_version, operation_id, instance_id, run_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ? FORMAT JSON, ?, ?, ?, ?, ?, ?)
            """;

    private sealed interface Entry permits EventEntry, StatsEntry, FieldAuditEntry {
    }

    private record EventEntry(TelemetryEvent event) implements Entry {
    }

    private record StatsEntry(AggregateStats stats) implements Entry {
    }

    private record FieldAuditEntry(FieldChangeRecord change) implements Entry {
    }

    private final Object progress = new Object();
    private final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private final int capacity;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final String changeSql;
    // Guarded by progress. A batch stays unsettled until its transaction returns.
    private long accepted;
    private long settled;
    private int directWrites;
    private boolean sealed;
    private boolean aborted;
    private long shutdownDeadline;
    private boolean shutdownReported;

    private final LongAdder writtenEvents = new LongAdder();
    private final LongAdder writtenStats = new LongAdder();
    private final LongAdder writtenFieldChanges = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final LongAdder failedBatches = new LongAdder();
    private final AtomicLong lastDropWarnAt = new AtomicLong();
    private volatile String lastError;

    public AsyncEventSink(JdbcTemplate jdbc, PlatformTransactionManager txManager, int queueSize) {
        this.capacity = Math.max(64, queueSize);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        // Security audit may run during a read-only query. Its INSERT must never join
        // or poison the caller's transaction (PostgreSQL aborts it on a failed write).
        this.tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.changeSql = resolveChangeSql(jdbc);
        Thread writer = new Thread(this::run, "telemetry-event-sink");
        writer.setDaemon(true);
        writer.start();
    }

    @Override
    public void accept(TelemetryEvent event) {
        if (event == null) {
            return;
        }
        enqueue(new EventEntry(event));
    }

    @Override
    public void acceptDurable(TelemetryEvent event) {
        acceptDurableConfirmed(event);
    }

    @Override
    public boolean acceptDurableConfirmed(TelemetryEvent event) {
        if (event == null) {
            return false;
        }
        return writeDirect(1, () -> {
            tx.executeWithoutResult(status -> {
                if (jdbc.update(event.traceWindowId() == null ? EVENT_SQL : WINDOW_EVENT_SQL, eventArgs(event)) != 1)
                    throw new IllegalStateException("Durable telemetry INSERT did not confirm one row");
            });
            writtenEvents.increment();
        }, "durable telemetry event write", Level.ERROR);
    }

    @Override
    public boolean acceptSecurityInCurrentTransaction(TelemetryEvent event) {
        var source = jdbc.getDataSource();
        if (event == null || event.type() != EventType.SECURITY || source == null
                || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || !org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !(org.springframework.transaction.support.TransactionSynchronizationManager.getResource(source)
                        instanceof org.springframework.jdbc.datasource.ConnectionHolder holder)) return false;
        try {
            if (holder.getConnection().getAutoCommit()) return false;
        } catch (SQLException failure) { throw new IllegalStateException("Cannot verify SECURITY transaction", failure); }
        synchronized (progress) {
            if (sealed) { dropped.increment(); return false; }
            directWrites++;
        }
        var inserted = new java.util.concurrent.atomic.AtomicBoolean();
        boolean registered = false;
        try {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            try {
                                if (inserted.get() && status == STATUS_COMMITTED) writtenEvents.increment();
                                else if (inserted.get() && status == STATUS_UNKNOWN) recordFailure(
                                        "transactional SECURITY commit is unconfirmed", 1,
                                        new IllegalStateException("Unknown transaction outcome"), Level.ERROR);
                            } finally {
                                synchronized (progress) { directWrites--; progress.notifyAll(); }
                            }
                        }
                    });
            registered = true;
            java.util.function.Supplier<Boolean> write = () -> {
                if (jdbc.update(event.traceWindowId() == null ? EVENT_SQL : WINDOW_EVENT_SQL, eventArgs(event)) != 1)
                    throw new IllegalStateException("Transactional SECURITY INSERT did not confirm one row");
                inserted.set(true);
                return true;
            };
            return TelemetryGuard.isInsideLogging() ? write.get() : TelemetryGuard.insideLogging(write);
        } catch (RuntimeException failure) {
            recordFailure("transactional SECURITY event write", 1, failure, Level.ERROR);
            throw failure;
        } finally {
            if (!registered) synchronized (progress) { directWrites--; progress.notifyAll(); }
        }
    }

    @Override
    public void acceptStats(AggregateStats stats) {
        if (stats == null) {
            return;
        }
        enqueue(new StatsEntry(stats));
    }

    /** A completed window does not compete with detailed events for queue capacity. */
    void writeStatsWindow(List<AggregateStats> stats) {
        writeDirect(stats.size(), () -> {
            List<Object[]> rows = stats.stream().map(this::statsArgs).toList();
            tx.executeWithoutResult(status -> jdbc.batchUpdate(STATS_SQL, rows));
            writtenStats.add(rows.size());
        }, "telemetry aggregate window write", Level.WARN);
    }

    @Override
    public void acceptFieldChange(FieldChangeRecord change) {
        if (change == null) {
            return;
        }
        enqueue(new FieldAuditEntry(change));
    }

    @Override
    public void acceptFieldChangeDurable(FieldChangeRecord change) {
        if (change == null) {
            return;
        }
        writeDirect(1, () -> {
            tx.executeWithoutResult(status -> jdbc.update(changeSql, changeArgs(change)));
            writtenFieldChanges.increment();
        }, "durable field audit write", Level.ERROR);
    }

    private void enqueue(Entry entry) {
        synchronized (progress) {
            if (!sealed && queue.size() < capacity) {
                queue.addLast(entry);
                accepted++;
                if (queue.size() == 1) {
                    progress.notifyAll();
                }
                return;
            }
            dropped.increment();
            if (sealed) {
                return;
            }
        }
        warnAboutDrops();
    }

    private boolean writeDirect(int rows, Runnable write, String description, Level level) {
        synchronized (progress) {
            if (sealed) {
                dropped.add(rows);
                return false;
            }
            directWrites++;
        }
        var confirmed = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            TelemetryGuard.insideLogging(() -> {
                try {
                    write.run();
                    confirmed.set(true);
                } catch (RuntimeException e) {
                    recordFailure(description, rows, e, level);
                }
            });
            return confirmed.get();
        } finally {
            synchronized (progress) {
                directWrites--;
                progress.notifyAll();
            }
        }
    }

    @Override
    public void flush() {
        flushBefore(System.nanoTime() + DEFAULT_DRAIN_TIMEOUT.toNanos());
    }

    void flushBefore(long deadline) {
        synchronized (progress) {
            if (awaitWrites(deadline, false)) {
                return;
            }
        }
        log.warn("Telemetry flush ended before the accepted queue was drained");
    }

    @Override
    public void close() {
        shutdownBefore(System.nanoTime() + DEFAULT_DRAIN_TIMEOUT.toNanos());
    }

    void shutdownBefore(long deadline) {
        String warning = null;
        synchronized (progress) {
            if (!sealed) {
                sealed = true;
                shutdownDeadline = deadline;
                progress.notifyAll();
            }
            boolean drained = awaitWrites(shutdownDeadline, true);
            if (shutdownReported) {
                return;
            }
            shutdownReported = true;
            if (!drained) {
                aborted = true;
                int discarded = queue.size();
                long unconfirmed = accepted - settled - discarded;
                queue.clear();
                dropped.add(discarded);
                lastError = ("Telemetry shutdown ended before all writes were confirmed "
                        + "(%d events discarded, %d events and %d direct writes in flight)")
                        .formatted(discarded, unconfirmed, directWrites);
                warning = lastError;
                progress.notifyAll();
            } else if (failedBatches.sum() != 0) {
                warning = "Telemetry writer stopped with %d failed writes during this run".formatted(failedBatches.sum());
            }
        }
        if (warning != null) {
            log.warn("{}", warning);
        }
    }

    private boolean awaitWrites(long deadline, boolean includeDirectWrites) {
        long target = accepted;
        try {
            while (!aborted && (settled < target || (includeDirectWrites && directWrites != 0))) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(progress, remaining);
            }
            return !aborted;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Состояние sink для self-observation (UI журнала, этап 9). */
    public SinkState getState() {
        synchronized (progress) {
            return new SinkState(queue.size(), writtenEvents.sum(), writtenStats.sum(),
                    writtenFieldChanges.sum(), dropped.sum(), failedBatches.sum(), lastError);
        }
    }

    public record SinkState(int queueSize, long writtenEvents, long writtenStats,
                            long writtenFieldChanges, long dropped, long failedBatches,
                            String lastError) {
    }

    private void run() {
        try {
            while (true) {
                List<Entry> batch;
                synchronized (progress) {
                    while (queue.isEmpty() && !sealed) {
                        progress.wait();
                    }
                    if (queue.isEmpty()) {
                        return;
                    }
                    batch = new ArrayList<>(Math.min(queue.size(), BATCH_SIZE));
                    while (!queue.isEmpty() && batch.size() < BATCH_SIZE) {
                        batch.add(queue.removeFirst());
                    }
                }
                writeEntries(batch);
                synchronized (progress) {
                    settled += batch.size();
                    progress.notifyAll();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeEntries(List<Entry> batch) {
        TelemetryGuard.insideLogging(() -> {
            try {
                List<Object[]> eventRows = new ArrayList<>();
                List<Object[]> windowEventRows = new ArrayList<>();
                List<Object[]> statsRows = new ArrayList<>();
                List<Object[]> changeRows = new ArrayList<>();
                for (Entry entry : batch) {
                    switch (entry) {
                        case EventEntry e -> (e.event().traceWindowId() == null ? eventRows : windowEventRows).add(eventArgs(e.event()));
                        case StatsEntry s -> statsRows.add(statsArgs(s.stats()));
                        case FieldAuditEntry c -> changeRows.add(changeArgs(c.change()));
                    }
                }
                tx.executeWithoutResult(status -> {
                    if (!eventRows.isEmpty()) {
                        jdbc.batchUpdate(EVENT_SQL, eventRows);
                    }
                    if (!windowEventRows.isEmpty()) jdbc.batchUpdate(WINDOW_EVENT_SQL, windowEventRows);
                    if (!statsRows.isEmpty()) {
                        jdbc.batchUpdate(STATS_SQL, statsRows);
                    }
                    if (!changeRows.isEmpty()) {
                        jdbc.batchUpdate(changeSql, changeRows);
                    }
                });
                writtenEvents.add(eventRows.size() + windowEventRows.size());
                writtenStats.add(statsRows.size());
                writtenFieldChanges.add(changeRows.size());
            } catch (RuntimeException e) {
                recordFailure("telemetry batch write", batch.size(), e, Level.WARN);
            }
        });
    }

    private void recordFailure(String description, int rows, RuntimeException error, Level level) {
        failedBatches.increment();
        lastError = error.toString();
        log.atLevel(level).log("{} failed ({} rows unconfirmed): {}", description, rows, error.toString());
    }

    private Object[] eventArgs(TelemetryEvent event) {
        var denial = event.type() == EventType.SECURITY && "WARN".equals(event.level())
                ? AccessDenial.read(event.payload()) : null;
        boolean technical = switch (event.type()) {
            case TRACE -> true;
            case ACTION, PERF_METHOD, ERROR -> "ERROR".equals(event.level());
            default -> false;
        };
        var metadata = OperationLogMetadata.read(event.payload(), technical);
        var fingerprint = metadata.fingerprint();
        Object[] args = new Object[]{
                event.type().name(),
                event.level(),
                event.startedAt() == null ? null : Timestamp.from(event.startedAt()),
                event.durationMs(),
                event.traceId(),
                event.userId(),
                event.sessionKey() == null ? null : event.sessionKey().toString(),
                event.operation(),
                event.entity(),
                event.entityId(),
                event.sqlCount(),
                event.sqlTotalMs() == null ? null : event.sqlTotalMs().doubleValue(),
                event.n1(),
                event.errorMessage(),
                event.payload(),
                denial == null ? null : denial.reference(),
                metadata.operationId(),
                metadata.occurrenceId(),
                metadata.occurredAt() == null ? null : Timestamp.from(metadata.occurredAt()),
                metadata.instanceId(),
                metadata.runId(),
                metadata.build(),
                fingerprint == null ? null : fingerprint.version(),
                fingerprint == null ? null : fingerprint.value(),
                fingerprint == null ? null : fingerprint.limited()
        };
        if (event.traceWindowId() == null) return args;
        Object[] withWindow = java.util.Arrays.copyOf(args, args.length + 1);
        withWindow[args.length] = event.traceWindowId();
        return withWindow;
    }

    /**
     * JSON parameter syntax is deliberately selected once at startup. Hibernate
     * maps {@code SqlTypes.JSON} to PostgreSQL jsonb and H2 json, but their JDBC
     * text parameter syntax differs. An unknown database fails closed instead
     * of silently losing field-audit records.
     */
    private static String resolveChangeSql(JdbcTemplate jdbc) {
        DataSource dataSource = jdbc.getDataSource();
        if (dataSource == null) {
            throw new IllegalStateException("Telemetry JdbcTemplate has no DataSource");
        }
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            String normalized = product == null ? "" : product.toLowerCase(Locale.ROOT);
            if (normalized.contains("postgresql")) {
                return POSTGRES_CHANGE_SQL;
            }
            if (normalized.equals("h2")) {
                return H2_CHANGE_SQL;
            }
            throw new IllegalStateException(
                    "Unsupported database for field-audit JSON payload: " + product);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Unable to determine database for field-audit JSON payload", e);
        }
    }

    private Object[] statsArgs(AggregateStats stats) {
        return new Object[]{
                stats.key(),
                Timestamp.from(stats.windowStart()),
                stats.count(),
                stats.totalMs(),
                stats.avgMs(),
                stats.minMs(),
                stats.maxMs(),
                stats.p95Ms(),
                stats.metricsVersion(),
                stats.scope(),
                stats.thresholdMs(),
                stats.slowCount(),
                stats.errorCount(),
                stats.ownTotalMs(),
                stats.windowEnd() == null ? null : Timestamp.from(stats.windowEnd()),
                stats.partialWindow(),
                stats.instanceId(),
                stats.runId(),
                stats.build()
        };
    }

    private Object[] changeArgs(FieldChangeRecord change) {
        return new Object[]{
                Timestamp.from(change.changedAt()),
                change.changeType(),
                change.entity(),
                change.entityId(),
                change.userId(),
                change.traceId(),
                change.fieldCount(),
                change.payload(),
                change.recordCode(),
                change.recordName(),
                change.payloadVersion(), change.operationId(), change.instanceId(), change.runId()
        };
    }

    private void warnAboutDrops() {
        long now = System.currentTimeMillis();
        long last = lastDropWarnAt.get();
        if (now - last >= DROP_WARN_INTERVAL_MS
                && lastDropWarnAt.compareAndSet(last, now)) {
            log.warn("telemetry queue full ({}), dropped {} events total",
                    capacity, dropped.sum());
        }
    }
}
