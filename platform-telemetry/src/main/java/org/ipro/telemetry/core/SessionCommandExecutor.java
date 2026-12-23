package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** One serial owner worker. No UI lock, administrator context, callback queue or physical logout. */
public final class SessionCommandExecutor implements SmartLifecycle, DisposableBean {
    private final UUID owner;
    private final DbClock clock;
    private final LocalPresenceRegistry presence;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final int querySeconds,lockMillis,transactionSeconds,batchSize,maximumUnconfirmed;
    private final long intervalMillis;
    private final long maxBackoffMillis;
    private volatile long generation;
    private final AtomicBoolean cycling = new AtomicBoolean();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task,"telemetry-session-commands"); thread.setDaemon(true); return thread;
    });
    private volatile boolean running;
    private ScheduledFuture<?> pending;
    private volatile String lastError;
    private volatile String databaseProduct;
    private final org.ipro.telemetry.api.EventSink auditSink;

    public SessionCommandExecutor(DataSource source, DbClock clock, LocalPresenceRegistry presence, TelemetryRunIdentity identity,
                                  Duration interval, int batchSize, int maximumUnconfirmed,
                                  int querySeconds, int lockMillis, int transactionSeconds) {
        this(source, clock, presence, identity, interval, batchSize, maximumUnconfirmed, querySeconds, lockMillis, transactionSeconds, TelemetryBridge.getSink());
    }
    public SessionCommandExecutor(DataSource source, DbClock clock, LocalPresenceRegistry presence, TelemetryRunIdentity identity,
                                  Duration interval, int batchSize, int maximumUnconfirmed,
                                  int querySeconds, int lockMillis, int transactionSeconds, org.ipro.telemetry.api.EventSink auditSink) {
        this(source, clock, presence, identity, interval, batchSize, maximumUnconfirmed,
                querySeconds, lockMillis, transactionSeconds, auditSink,
                interval.compareTo(Duration.ofSeconds(60)) > 0 ? interval : Duration.ofSeconds(60));
    }
    public SessionCommandExecutor(DataSource source, DbClock clock, LocalPresenceRegistry presence, TelemetryRunIdentity identity,
                                  Duration interval, int batchSize, int maximumUnconfirmed,
                                  int querySeconds, int lockMillis, int transactionSeconds,
                                  org.ipro.telemetry.api.EventSink auditSink, Duration maxBackoff) {
        this.clock=Objects.requireNonNull(clock); this.presence=Objects.requireNonNull(presence);
        this.auditSink = auditSink;
        owner=UUID.fromString(identity.origin().runId()); intervalMillis=interval.toMillis();
        maxBackoffMillis = maxBackoff.toMillis();
        if (intervalMillis<1 || maxBackoffMillis<intervalMillis || batchSize<1 || batchSize>256 || maximumUnconfirmed<batchSize || maximumUnconfirmed>4096
                || querySeconds<1 || lockMillis<1 || lockMillis>=querySeconds*1000L || transactionSeconds<querySeconds)
            throw new IllegalArgumentException("Invalid command executor bounds");
        this.batchSize=batchSize; this.maximumUnconfirmed=maximumUnconfirmed;
        this.querySeconds=querySeconds; this.lockMillis=lockMillis; this.transactionSeconds=transactionSeconds;
        jdbc=new JdbcTemplate(source); transaction=new TransactionTemplate(new JdbcTransactionManager(source));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED); transaction.setTimeout(transactionSeconds);
    }
    @Override public synchronized void start() {
        if (running) return; running=true;
        schedule(++generation, ThreadLocalRandom.current().nextLong(intervalMillis), intervalMillis);
    }
    private void schedule(long cycle, long waitMillis, long previousDelay) {
        pending = worker.schedule(() -> runCycle(cycle, previousDelay), waitMillis, TimeUnit.MILLISECONDS);
    }
    private void runCycle(long cycle, long previousDelay) {
        synchronized (this) { if (!running || cycle != generation) return; }
        long delay = intervalMillis;
        try {
            executeCycle(() -> running && cycle == generation && !Thread.currentThread().isInterrupted());
            lastError = null;
        } catch (RuntimeException failure) {
            var kind = SessionCommandFailures.classify(failure, databaseProduct);
            String label = kind == SessionCommandFailures.Kind.OTHER ? failure.getClass().getSimpleName() : kind.name();
            if (!label.equals(lastError)) {
                var logger = LoggerFactory.getLogger("ipro.telemetry.commands");
                if (kind == SessionCommandFailures.Kind.PROTOCOL) logger.error("Session command protocol conflict; local receipts retained ({})", failure.getMessage());
                else logger.warn("Session command exchange failed ({})", label);
            }
            lastError = label;
            delay = previousDelay + Math.min(previousDelay, maxBackoffMillis - previousDelay);
        }
        synchronized (this) {
            if (running && cycle == generation) schedule(cycle, delay, delay);
        }
    }
    @Override public synchronized void stop() { running=false; generation++; if (pending!=null) { pending.cancel(true); pending=null; } }
    @Override public boolean isRunning() { return running; }
    @Override public void destroy() { stop(); worker.shutdownNow(); }

    void executeCycle() {
        executeCycle(() -> true);
    }
    void executeCycle(java.util.function.BooleanSupplier accepting) {
        if (!cycling.compareAndSet(false,true)) return;
        try {
            acknowledge(); // Never apply more while an earlier outcome is unconfirmed.
            if (!accepting.getAsBoolean()) return;
            var commands=execute((connection,sql) -> sql.pendingForOwner(connection,querySeconds,owner,batchSize));
            if (!commands.isEmpty() && !clock.refresh()) throw new IllegalStateException("Command execution requires fresh database time");
            for (var command:commands) {
                if (!accepting.getAsBoolean() || Thread.currentThread().isInterrupted()) break;
                if (presence.terminate(command,owner,clock,maximumUnconfirmed,accepting)==null) break;
            }
            acknowledge(); lastError=null;
        } finally { cycling.set(false); }
    }
    String lastError() { return lastError; }
    private void acknowledge() {
        List<LocalPresenceRegistry.Termination> receipts=presence.unconfirmedTerminations();
        if (receipts.isEmpty()) return;
        var commands = execute((connection,sql) -> {
            java.time.Instant now;
            try (var statement=connection.createStatement()) {
                statement.setQueryTimeout(querySeconds); now=clock.dialect(connection).clock().read(statement);
            }
            if (now==null) throw new SQLException("Missing acknowledgement database time");
            var results = new java.util.ArrayList<org.ipro.telemetry.api.SessionTerminationService.Command>();
            for (var receipt : receipts) {
                sql.confirm(connection, querySeconds, owner, receipt, now);
                results.add(sql.find(connection, querySeconds, receipt.command().commandId()));
            }
            return results;
        });
        // Result audit runs after ACK commit, outside any registry transaction. Retain the receipt on any uncertainty.
        for (int index = 0; index < receipts.size(); index++) {
            var command = commands.get(index);
            if (command.resultMessage() != null) {
                if (!org.ipro.telemetry.api.SessionTerminationService.RESULT_AUDIT_UNCONFIRMED.equals(command.resultMessage()))
                    throw new SessionCommandProtocolException("Conflicting command audit status");
                if (!SessionControlAudit.write(auditSink, command, "RESULT", command.completedAt(), null))
                    throw new org.ipro.telemetry.api.SessionTerminationService.AuditUnavailableException(command.commandId());
                execute((connection, sql) -> { sql.confirmAudit(connection, querySeconds, owner, command); return null; });
            }
            presence.confirmTermination(receipts.get(index));
        }
    }
    private <T> T execute(Work<T> work) {
        return TelemetryGuard.insideLogging(() -> transaction.execute(status -> jdbc.execute((ConnectionCallback<T>) connection -> {
            var dialect=clock.dialect(connection); var sql=dialect.requireSessionCommands();
            databaseProduct = dialect.product();
            RegistryConnections.limitNetworkWait(connection,transactionSeconds);
            try (var scope=dialect.registryTimeouts().configure(connection,querySeconds,lockMillis,transactionSeconds)) {
                return work.run(connection,sql);
            }
        })));
    }
    @FunctionalInterface private interface Work<T> { T run(Connection connection,SessionCommandsJdbc sql) throws SQLException; }
}
