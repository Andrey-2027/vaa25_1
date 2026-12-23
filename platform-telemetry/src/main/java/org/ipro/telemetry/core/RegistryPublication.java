package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.ipro.telemetry.api.RegistryHealth;
import org.ipro.telemetry.api.RegistryHealth.State;
import org.ipro.telemetry.api.TraceService.TraceWindow;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.InstanceState;
import org.ipro.telemetry.core.DiagnosticRegistry.SessionSnapshot;
import org.ipro.telemetry.core.DiagnosticRegistry.SessionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Publishes this JVM and its sessions on a dedicated worker, using the application's existing datasource. */
public final class RegistryPublication implements SmartLifecycle, DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger("ipro.telemetry.registry");
    private static final AtomicLong VERSIONS = new AtomicLong();
    private static final int PROTOCOL_VERSION = 1;
    private static final int SESSION_BATCH_SIZE = 64;
    private static final String CLEANUP_JOB = "registry-retention";
    private static final int CLEANUP_BATCH_SIZE = 500;
    private static final Duration CHECK_INTERVAL = Duration.ofMinutes(1);
    private static final Duration CLEANUP_INTERVAL = Duration.ofDays(1);

    private final DataSource source;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final DbClock clock;
    private final TelemetryRunIdentity identity;
    private final EventSink eventSink;
    private final TraceServiceImpl traceSync;
    private final LocalPresenceRegistry presence;
    private volatile SessionCommandExecutor sessionCommands;
    private volatile BooleanSupplier maintenanceGate;
    private final RetentionJobLease cleanupLease;
    private final Duration deleteAfter;
    private final AtomicBoolean cleaning = new AtomicBoolean();
    private final UUID runId;
    private final long intervalNanos;
    private final long staleAfterNanos;
    private final long maxBackoffNanos;
    private final int querySeconds;
    private final int lockMillis;
    private final int transactionSeconds;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "telemetry-registry-publisher");
        thread.setDaemon(true);
        return thread;
    });

    private volatile ExchangeState latest = new ExchangeState(null, 0, null);
    private volatile boolean running;
    private ScheduledFuture<?> pending;
    private long generation;
    private boolean shutdownStarted;
    private SessionCursors sessionCursors = new SessionCursors(null, null);

    public RegistryPublication(DataSource source, DbClock clock, TelemetryRunIdentity identity, EventSink eventSink,
                               Duration interval, Duration staleAfter, Duration maxBackoff,
                               int querySeconds, int lockMillis, int transactionSeconds) {
        this(source, clock, identity, eventSink, interval, staleAfter, maxBackoff,
                querySeconds, lockMillis, transactionSeconds, null);
    }

    public RegistryPublication(DataSource source, DbClock clock, TelemetryRunIdentity identity, EventSink eventSink,
                               Duration interval, Duration staleAfter, Duration maxBackoff,
                               int querySeconds, int lockMillis, int transactionSeconds, TraceServiceImpl traceService) {
        this(source, clock, identity, eventSink, interval, staleAfter, maxBackoff,
                querySeconds, lockMillis, transactionSeconds, traceService, Duration.ofDays(7));
    }

    public RegistryPublication(DataSource source, DbClock clock, TelemetryRunIdentity identity, EventSink eventSink,
                               Duration interval, Duration staleAfter, Duration maxBackoff,
                               int querySeconds, int lockMillis, int transactionSeconds, TraceServiceImpl traceService,
                               Duration deleteAfter) {
        this(source, clock, identity, eventSink, interval, staleAfter, maxBackoff, querySeconds, lockMillis,
                transactionSeconds, traceService, deleteAfter, null);
    }

    public RegistryPublication(DataSource source, DbClock clock, TelemetryRunIdentity identity, EventSink eventSink,
                               Duration interval, Duration staleAfter, Duration maxBackoff,
                               int querySeconds, int lockMillis, int transactionSeconds, TraceServiceImpl traceService,
                               Duration deleteAfter, LocalPresenceRegistry presence) {
        intervalNanos = interval.toNanos();
        staleAfterNanos = staleAfter.toNanos();
        maxBackoffNanos = maxBackoff.toNanos();
        if (intervalNanos <= 0 || staleAfterNanos <= intervalNanos || maxBackoffNanos < intervalNanos
                || lockMillis <= 0 || querySeconds <= 0 || transactionSeconds <= 0
                || lockMillis >= 1_000L * querySeconds || querySeconds > transactionSeconds
                || deleteAfter.isNegative() || deleteAfter.isZero()) {
            throw new IllegalArgumentException("Invalid telemetry registry intervals or timeouts");
        }
        var manager = new JdbcTransactionManager(source);
        this.source = manager.getDataSource();
        this.jdbc = new JdbcTemplate(this.source);
        this.jdbc.setQueryTimeout(querySeconds);
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(transactionSeconds);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
        this.identity = identity;
        this.runId = UUID.fromString(identity.origin().runId());
        this.eventSink = eventSink;
        this.traceSync = traceService != null && traceService.usesRegistrySync() ? traceService : null;
        this.presence = presence;
        this.cleanupLease = new RetentionJobLease(jdbc, runId.toString(), 60, clock);
        this.deleteAfter = deleteAfter;
        this.querySeconds = querySeconds;
        this.lockMillis = lockMillis;
        this.transactionSeconds = transactionSeconds;
    }

    @Override
    public synchronized void start() {
        if (running || shutdownStarted) {
            return;
        }
        running = true;
        long cycle = ++generation;
        schedule(cycle, ThreadLocalRandom.current().nextLong(intervalNanos), intervalNanos);
    }

    /** Wired only with the enabled request gate and owner executor; no extra SQL on disabled profiles. */
    public void setSessionCommands(SessionCommandExecutor executor) { sessionCommands = executor; }

    /** Wired only when application security confirms active login admission; publisher never reads diag_maintenance. */
    public void setMaintenanceGate(BooleanSupplier active) { maintenanceGate = active; }

    @Override
    public synchronized void stop() {
        running = false;
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void destroy() {
        stop();
        worker.shutdownNow();
    }

    public void publishOnShutdown() {
        long version;
        synchronized (this) {
            if (shutdownStarted || generation == 0) {
                return;
            }
            shutdownStarted = true;
            stop();
            version = VERSIONS.incrementAndGet();
        }
        TelemetryGuard.insideLogging(() -> exchange(InstanceState.STOPPED, version));
    }

    public RegistryHealth health() {
        ExchangeState state = latest;
        Duration age = state.publishedAt() == null ? null
                : Duration.ofNanos(clock.monotonicNanos() - state.completedNanos());
        State status;
        if (state.error() != null) {
            status = State.UNAVAILABLE;
        } else if (age == null) {
            status = State.STARTING;
        } else {
            status = age.toNanos() >= staleAfterNanos ? State.STALE : State.ONLINE;
        }
        return new RegistryHealth(status, state.publishedAt(), age, state.error());
    }

    private void schedule(long cycle, long waitNanos, long previousDelay) {
        pending = worker.schedule(() -> runCycle(cycle, previousDelay), waitNanos, TimeUnit.NANOSECONDS);
    }

    private void runCycle(long cycle, long previousDelay) {
        long version;
        synchronized (this) {
            if (!running || cycle != generation) {
                return;
            }
            version = VERSIONS.incrementAndGet();
        }
        Exchange published;
        try {
            published = TelemetryGuard.insideLogging(() -> exchange(InstanceState.UP, version));
        } catch (RuntimeException failure) {
            complete(cycle, null, errorLabel(failure), previousDelay);
            return;
        }
        complete(cycle, published, null, previousDelay);
    }

    private synchronized void complete(long cycle, Exchange published, String error, long previousDelay) {
        if (!running || cycle != generation) {
            return;
        }
        ExchangeState previous = latest;
        long waitNanos = intervalNanos;
        if (error == null) {
            clock.acceptRegistrySample(published.sample());
            if (traceSync != null) {
                if (traceSync.addressedTracingEnabled()) traceSync.applyAddressedWindows(published.addressedWindows(), published.sample().anchor(), published.localRevision());
                else traceSync.applyRegistryWindows(published.windows(), published.sample().anchor(), published.localRevision());
            }
            sessionCursors = published.sessionCursors();
            latest = new ExchangeState(published.sample().dbTime(), clock.monotonicNanos(), null);
            if (previous.error() != null) {
                LOG.info("Diagnostic registry publication recovered");
            }
        } else {
            latest = new ExchangeState(previous.publishedAt(), previous.completedNanos(), error);
            if (!error.equals(previous.error())) {
                LOG.warn("Diagnostic registry publication failed ({})", error);
            }
            waitNanos = previousDelay + Math.min(previousDelay, maxBackoffNanos - previousDelay);
        }
        schedule(cycle, waitNanos, waitNanos);
    }

    private Exchange exchange(InstanceState state, long version) {
        var endpoint = identity.endpoint();
        var origin = endpoint.origin();
        var sink = eventSink instanceof AsyncEventSink async ? async.getState() : null;
        boolean syncWindows = state == InstanceState.UP && traceSync != null;
        long revision = syncWindows ? traceSync.localWindowRevision() : 0;
        var cursors = sessionCursors;
        var sessions = state == InstanceState.UP && presence != null
                ? presence.snapshotForPublication(cursors.localAfter(), SESSION_BATCH_SIZE) : null;
        boolean traceApplicationsEnabled = traceSync != null && traceSync.addressedTracingEnabled();
        var traceApplications = traceApplicationsEnabled && sessions != null ? traceSync.traceApplications(runId)
                : Map.<UUID, AddressedTraceWindows.AppliedTrace>of();
        var operations = sessions != null && TelemetryGuard.isEnabled() ? sessions.instanceOperations() : null;
        String instanceDetails = operations == null || operations.total() == 0 ? null
                : PayloadJson.json(Map.of("schemaVersion", 1, "running", runningDetails(operations)));
        return registryTransaction((connection, dialect, registry, holder) -> {
            DbClock.Sample sample;
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(timeout(holder));
                sample = clock.registrySample(statement, dialect.clock());
            }
            long clockAgeMs = TimeUnit.NANOSECONDS.toMillis(clock.monotonicNanos() - sample.midpointNanos());
            var snapshot = new InstanceSnapshot(runId, boundedLabel(origin.instanceId()), identity.kind(),
                    boundedLabel(identity.computer()), identity.pid(), endpoint.port(), boundedLabel(origin.build()),
                    PROTOCOL_VERSION, capabilities(sink),
                    state, sink == null ? 0 : sink.queueSize(), sink == null ? 0 : sink.dropped(),
                    sink == null ? 0 : sink.failedBatches(), clockAgeMs, version,
                    operations == null ? null : operations.total(), instanceDetails);
            if (!registry.publishInstance(connection, timeout(holder), snapshot, sample.dbTime())) {
                throw new SQLException("Registry snapshot was rejected", "40001");
            }
            if (state == InstanceState.STOPPED) {
                registry.endOwnedSessions(connection, timeout(holder), runId, sample.dbTime());
            }
            var nextCursors = cursors;
            if (sessions != null) {
                var rows = sessions.sessions().stream().map(session -> sessionRow(session, sample, runId, version,
                        traceApplications.get(session.session().sessionKey()))).toList();
                registry.publishActiveSessions(connection, timeout(holder), rows, sample.dbTime());
                if (traceApplicationsEnabled) registry.publishTraceApplications(connection, timeout(holder), rows);
                var keys = registry.readActiveSessionKeys(connection, timeout(holder), runId, cursors.databaseAfter(),
                        SESSION_BATCH_SIZE);
                var closed = keys.stream().filter(key -> !sessions.liveKeys().contains(key)).toList();
                registry.endActiveSessions(connection, timeout(holder), runId, closed, sample.dbTime(), version);
                nextCursors = new SessionCursors(sessions.nextAfter(),
                        keys.size() == SESSION_BATCH_SIZE ? keys.getLast() : null);
            }
            boolean addressed = syncWindows && traceSync.addressedTracingEnabled();
            if (state == InstanceState.STOPPED && traceSync != null && traceSync.addressedTracingEnabled())
                traceSync.removeEndedWindows(connection, timeout(holder), runId);
            List<TraceWindow> windows = syncWindows && !addressed
                    ? registry.readTraceWindows(connection, timeout(holder), sample.dbTime()) : List.of();
            var addressedWindows = addressed ? traceSync.readAddressedWindows(connection, timeout(holder), sample.dbTime(), runId) : List.<org.ipro.telemetry.api.TraceService.Window>of();
            return new Exchange(sample, windows, revision, nextCursors, addressedWindows);
        });
    }

    static SessionSnapshot sessionRow(LocalPresenceRegistry.PublishedSession publication, DbClock.Sample sample,
                                      UUID runId, long version) {
        return sessionRow(publication, sample, runId, version, null);
    }
    static SessionSnapshot sessionRow(LocalPresenceRegistry.PublishedSession publication, DbClock.Sample sample,
                                      UUID runId, long version, AddressedTraceWindows.AppliedTrace application) {
        var session = publication.session();
        var counters = session.counters();
        var details = new HashMap<String, Object>();
        details.put("schemaVersion", 2);
        details.put("observed", Map.of("action", publication.action() != null, "browser", publication.browser() != null));
        details.put("running", runningDetails(session.running()));
        var completed = session.lastCompleted();
        if (completed != null) {
            var last = new HashMap<>(operationDetails(completed.operationId(), completed.label(), completed.elapsedNanos()));
            Instant completedAt = eventTime(publication.completed(), sample);
            last.put("completedAt", completedAt == null ? null : completedAt.toString());
            details.put("lastCompleted", last);
        }
        details.put("errorsLimited", counters.errorsLimited());
        if (publication.closure() != null) {
            var closure = publication.closure();
            var fields = new HashMap<String, Object>();
            fields.put("state", closure.state()); fields.put("waitMillis", closure.waitMillis());
            fields.put("delayed", closure.delayed()); fields.put("error", closure.error());
            details.put("closure", fields);
        }
        return new SessionSnapshot(session.sessionKey(), runId, session.user(), eventTime(publication.login(), sample),
                eventTime(publication.action(), sample), eventTime(publication.browser(), sample),
                session.activeForm(), session.running().total(), PayloadJson.json(details),
                counterValue(counters.slowCount15m()), counterValue(counters.errorCount15m()),
                publication.closing() ? SessionState.CLOSING : SessionState.ACTIVE, publication.closing() ? "REVOKED" : null,
                version, application == null ? null : application.windowId(),
                application == null ? null : application.until(), application == null ? null : eventTime(application.at(), sample));
    }

    private static List<Map<String, Object>> runningDetails(LocalPresenceRegistry.ActiveOperations running) {
        return running.items().stream()
                .map(operation -> operationDetails(operation.operationId(), operation.label(), operation.elapsedNanos()))
                .toList();
    }

    private static Map<String, Object> operationDetails(String operationId, String label, long elapsedNanos) {
        return Map.of("operationId", operationId, "label", label, "durationMs", TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
    }

    private static Instant eventTime(DbClock.EventTime event, DbClock.Sample sample) {
        return event == null ? null : event.at(sample);
    }

    private static Integer counterValue(Long count) {
        return count == null ? null : (int) Math.min(Integer.MAX_VALUE, count);
    }

    @Scheduled(fixedDelay = 60_000)
    void purgeExpiredRegistry() {
        if (!running || !cleaning.compareAndSet(false, true)) {
            return;
        }
        try {
            TelemetryGuard.insideLogging(this::purgeRegistry);
        } finally {
            cleaning.set(false);
        }
    }

    private void purgeRegistry() {
        RetentionJobLease.Token lease = null;
        int deleted = 0;
        try {
            lease = cleanupLease.tryAcquire(CLEANUP_JOB);
            if (lease == null) {
                return;
            }
            Instant cutoff = cleanupLease.now().minus(deleteAfter);
            int sessions = purgeBatch(lease, cutoff, true);
            deleted = sessions;
            int instances = purgeBatch(lease, cutoff, false);
            deleted += instances;
            Duration delay = sessions == CLEANUP_BATCH_SIZE || instances == CLEANUP_BATCH_SIZE
                    ? CHECK_INTERVAL : CLEANUP_INTERVAL;
            finishCleanup(lease, delay, deleted, null);
        } catch (CleanupLeaseLost lost) {
            LOG.info("Diagnostic registry cleanup stopped after losing its lease or stopping the publisher");
        } catch (RuntimeException failure) {
            String label = errorLabel(failure);
            LOG.warn("Diagnostic registry cleanup failed ({})", label);
            if (lease != null) {
                try {
                    finishCleanup(lease, CHECK_INTERVAL, deleted, label);
                } catch (RuntimeException finishFailure) {
                    LOG.warn("Could not publish diagnostic registry cleanup failure ({})", errorLabel(finishFailure));
                }
            }
        }
    }

    private int purgeBatch(RetentionJobLease.Token lease, Instant cutoff, boolean sessions) {
        return registryTransaction((connection, dialect, registry, holder) -> {
            // The renewal locks the lease row until this bounded delete commits.
            if (!running || !cleanupLease.renew(lease)) {
                throw new CleanupLeaseLost();
            }
            return sessions
                    ? registry.deleteExpiredSessions(connection, timeout(holder), cutoff, CLEANUP_BATCH_SIZE)
                    : registry.deleteExpiredEmptyInstances(connection, timeout(holder), cutoff, CLEANUP_BATCH_SIZE);
        });
    }

    private void finishCleanup(RetentionJobLease.Token lease, Duration delay, int deleted, String error) {
        if (!cleanupLease.finish(lease, cleanupLease.now().plus(delay), deleted, error)) {
            throw new CleanupLeaseLost();
        }
    }

    private <T> T registryTransaction(RegistryWork<T> work) {
        return transaction.execute(status -> jdbc.execute((ConnectionCallback<T>) connection -> {
            RegistryConnections.limitNetworkWait(connection, transactionSeconds);
            var dialect = clock.dialect(connection);
            var registry = dialect.requireRegistry(traceSync != null && traceSync.addressedTracingEnabled());
            var holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(source);
            try (var scope = dialect.registryTimeouts().configure(connection, querySeconds, lockMillis, transactionSeconds)) {
                T result = work.execute(connection, dialect, registry, holder);
                holder.getTimeToLiveInMillis();
                return result;
            }
        }));
    }

    private int timeout(ConnectionHolder holder) {
        return Math.min(querySeconds, holder.getTimeToLiveInSeconds());
    }

    String capabilities(AsyncEventSink.SinkState sink) {
        return "INSTANCE_HEARTBEAT" + (sink == null ? "" : ",WRITER_COUNTERS")
                + (traceSync == null ? "" : ",TRACE_SYNC" + (traceSync.addressedTracingEnabled() ? ",SESSION_TRACE" : ""))
                + (presence == null ? "" : ",SESSION_PRESENCE,INSTANCE_OPERATIONS")
                + (sessionCommands != null && sessionCommands.isRunning() ? "," + SessionCommandsJdbc.CAPABILITY : "")
                + (maintenanceGate != null && maintenanceGate.getAsBoolean() ? "," + MaintenanceGateSupport.CAPABILITY : "");
    }

    private static String boundedLabel(String label) {
        if (label == null || label.length() <= 255) {
            return label;
        }
        return label.substring(0, Character.isHighSurrogate(label.charAt(254)) ? 254 : 255);
    }

    private static String errorLabel(RuntimeException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                return sql.getClass().getSimpleName() + (state != null && state.matches("[A-Z0-9]{5}")
                        ? " (" + state + ")" : "");
            }
        }
        return error.getClass().getSimpleName();
    }

    private record Exchange(DbClock.Sample sample, List<TraceWindow> windows, long localRevision,
                            SessionCursors sessionCursors, List<org.ipro.telemetry.api.TraceService.Window> addressedWindows) { }

    private record SessionCursors(UUID localAfter, UUID databaseAfter) { }

    private record ExchangeState(Instant publishedAt, long completedNanos, String error) { }

    @FunctionalInterface
    private interface RegistryWork<T> {
        T execute(Connection connection, TelemetrySqlDialect dialect, DiagnosticRegistry registry,
                  ConnectionHolder holder) throws SQLException;
    }

    private static final class CleanupLeaseLost extends RuntimeException { }
}
