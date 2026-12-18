package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.SessionTerminationService;
import org.ipro.telemetry.api.UserContext;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Audited command admission. Physical execution and its result audit belong to the owner worker. */
public final class SessionTerminationServiceImpl implements SessionTerminationService {
    private static final int ADMISSION_ATTEMPTS = 3;
    private volatile String databaseProduct;
    private final JdbcTemplate jdbc;
    private final DbClock clock;
    private final boolean enabled;
    private final Duration staleAfter;
    private final int ttlSeconds, querySeconds, lockMillis, transactionSeconds;
    private final TransactionTemplate transaction;
    private final EventSink auditSink;

    public SessionTerminationServiceImpl(JdbcTemplate jdbc, DbClock clock, boolean enabled, Duration requestTtl,
                                         Duration staleAfter, int querySeconds, int lockMillis, int transactionSeconds) {
        this(jdbc, clock, enabled, requestTtl, staleAfter, querySeconds, lockMillis, transactionSeconds, TelemetryBridge.getSink());
    }
    public SessionTerminationServiceImpl(JdbcTemplate jdbc, DbClock clock, boolean enabled, Duration requestTtl,
                                         Duration staleAfter, int querySeconds, int lockMillis, int transactionSeconds, EventSink auditSink) {
        this.jdbc = Objects.requireNonNull(jdbc); this.clock = Objects.requireNonNull(clock); this.enabled = enabled;
        this.auditSink = auditSink;
        this.staleAfter = Objects.requireNonNull(staleAfter);
        Objects.requireNonNull(requestTtl);
        if (requestTtl.isNegative() || requestTtl.isZero() || requestTtl.getNano() != 0 || requestTtl.getSeconds() > Integer.MAX_VALUE
                || staleAfter.isNegative() || staleAfter.isZero() || querySeconds < 1 || lockMillis < 1
                || lockMillis >= querySeconds * 1000L || transactionSeconds < querySeconds)
            throw new IllegalArgumentException("Invalid session termination duration or timeouts");
        ttlSeconds = (int) requestTtl.getSeconds(); this.querySeconds = querySeconds;
        this.lockMillis = lockMillis; this.transactionSeconds = transactionSeconds;
        transaction = new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED); transaction.setTimeout(transactionSeconds);
    }
    @Override public boolean enabled() { return enabled; }
    @Override public Command request(UUID commandId, Target target, String reason) {
        requireAvailable(); Objects.requireNonNull(commandId); Objects.requireNonNull(target);
        if (reason == null || reason.isBlank() || reason.length() > 500) throw new IllegalArgumentException("A termination reason of 1..500 characters is required");
        String normalized = reason.strip(); String actor = UserContext.defaultInstance().currentUsername(); UUID actorSession = SessionKeys.current();
        if (actor == null || actor.isBlank() || actor.length() > 64) throw new IllegalArgumentException("Invalid command author");
        var preparation = execute((connection, sql) -> {
            Command previous = sql.find(connection, querySeconds, commandId);
            if (previous != null) return new Preparation(sameRequest(previous, target, actor, actorSession, normalized), true);
            UUID pending = sql.pending(connection, querySeconds, target);
            if (pending != null) throw new PendingCommandException(pending);
            var times = sql.times(connection, querySeconds, ttlSeconds);
            sql.requireTarget(connection, querySeconds, target, times.createdAt().minus(staleAfter));
            return new Preparation(new Command(commandId, 1, target, actor, actorSession, normalized, times.createdAt(), times.until(),
                    State.PENDING, null, null, null, null), false);
        });
        if (preparation.existing()) return preparation.command();
        var candidate = preparation.command();
        // No registry connection/transaction is held while the independent journal transaction commits.
        if (!SessionControlAudit.write(auditSink, candidate, "REQUESTED", candidate.createdAt(), null)) throw new AuditUnavailableException(commandId);
        try { return admit(candidate); }
        catch (OutcomeUnknownException unknown) { throw unknown; } // Never call a possibly committed command rejected.
        catch (RuntimeException rejected) {
            boolean confirmed = false;
            try {
                var rejectedAt = execute((connection, sql) -> sql.times(connection, querySeconds, ttlSeconds).createdAt());
                String code = rejected instanceof TargetUnavailableException unavailable ? unavailable.code() : rejected.getClass().getSimpleName();
                confirmed = SessionControlAudit.write(auditSink, candidate, "REJECTED", rejectedAt, code);
            } catch (RuntimeException unavailable) { rejected.addSuppressed(unavailable); }
            if (!confirmed)
                org.slf4j.LoggerFactory.getLogger("ipro.telemetry.commands").error("Rejected termination request audit is unconfirmed: commandId={}", commandId);
            throw rejected;
        }
    }
    private Command admit(Command candidate) {
        UUID commandId = candidate.commandId(); var target = candidate.target(); var actor = candidate.requestedBy();
        var actorSession = candidate.requestedBySessionKey(); var normalized = candidate.reason();
        for (int attempt = 1; ; attempt++) {
            var bodyCompleted = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                return execute((connection, sql) -> {
                    Command previous = sql.find(connection, querySeconds, commandId);
                    if (previous != null) {
                        Command saved = sameRequest(previous, target, actor, actorSession, normalized);
                        bodyCompleted.set(true);
                        return saved;
                    }
                    var times = sql.times(connection, querySeconds, ttlSeconds);
                    if (!candidate.expiresAt().isAfter(times.createdAt())) throw new TargetUnavailableException("REQUEST_EXPIRED");
                    var cutoff = times.createdAt().minus(staleAfter);
                    String capabilities = sql.requireTarget(connection, querySeconds, target, cutoff);
                    var command = candidate;
                    if (sql.insert(connection, querySeconds, command, cutoff, capabilities) != 1) throw new TargetUnavailableException("CHANGED");
                    bodyCompleted.set(true);
                    return command;
                });
            } catch (RuntimeException failure) {
                var kind = SessionCommandFailures.classify(failure, databaseProduct);
                if (kind == SessionCommandFailures.Kind.PROTOCOL) throw failure;
                if (kind.retryAdmission() && attempt < ADMISSION_ATTEMPTS && !Thread.currentThread().isInterrupted()) continue;
                if (kind == SessionCommandFailures.Kind.UNIQUE) {
                    // PostgreSQL has aborted the first transaction. Resolve uniqueness only in a fresh transaction.
                    try {
                        return execute((connection, sql) -> {
                            Command previous = sql.find(connection, querySeconds, commandId);
                            if (previous != null) return sameRequest(previous, target, actor, actorSession, normalized);
                            UUID pending = sql.pending(connection, querySeconds, target);
                            if (pending != null) throw new PendingCommandException(pending);
                            throw failure;
                        });
                    } catch (PendingCommandException | RequestConflictException known) { throw known; }
                    catch (RuntimeException unavailable) {
                        if (unavailable == failure) throw failure;
                        throw new OutcomeUnknownException(commandId, unavailable);
                    }
                }
                // A callback that returned successfully may have committed even if transaction completion/cleanup failed.
                // A timeout during transaction completion does not prove that COMMIT was rolled back.
                boolean completionUncertain = bodyCompleted.get() && !kind.retryAdmission()
                        && kind != SessionCommandFailures.Kind.CONSTRAINT;
                if (!kind.uncertain() && !completionUncertain) throw failure;
                try {
                    var saved = find(commandId);
                    if (saved.isPresent()) return sameRequest(saved.get(), target, actor, actorSession, normalized);
                } catch (RequestConflictException conflict) { throw conflict; }
                catch (RuntimeException unavailable) { failure.addSuppressed(unavailable); }
                throw new OutcomeUnknownException(commandId, failure);
            }
        }
    }
    private record Preparation(Command command, boolean existing) { }
    @Override public Optional<Command> find(UUID commandId) {
        requireAvailable(); Objects.requireNonNull(commandId);
        return Optional.ofNullable(execute((connection, sql) -> sql.find(connection, querySeconds, commandId)));
    }
    @Override public Optional<Inspection> inspect(UUID commandId) {
        requireAvailable(); Objects.requireNonNull(commandId);
        return Optional.ofNullable(execute((connection, sql) -> {
            Command command = sql.find(connection, querySeconds, commandId);
            if (command == null) return null;
            var readAt = sql.times(connection, querySeconds, ttlSeconds).createdAt();
            return new Inspection(command, sql.sessionStatus(connection, querySeconds, command.target()), readAt);
        }));
    }
    private static Command sameRequest(Command saved, Target target, String actor, UUID actorSession, String reason) {
        if (!saved.target().equals(target) || !saved.requestedBy().equals(actor)
                || !Objects.equals(saved.requestedBySessionKey(), actorSession) || !saved.reason().equals(reason))
            throw new RequestConflictException();
        return saved;
    }
    private void requireAvailable() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
                || auth.getAuthorities().stream().noneMatch(role -> "ROLE_ADMIN".equals(role.getAuthority())))
            throw new AccessDeniedException("Session termination requires ROLE_ADMIN");
        if (!enabled) throw new UnsupportedOperationException("Session termination is disabled");
    }
    private <T> T execute(Work<T> work) {
        return TelemetryGuard.insideLogging(() -> transaction.execute(status -> jdbc.execute((ConnectionCallback<T>) connection -> {
            var dialect = clock.dialect(connection); var sql = dialect.requireSessionCommands();
            databaseProduct = dialect.product();
            RegistryConnections.limitNetworkWait(connection, transactionSeconds);
            try (var scope = dialect.registryTimeouts().configure(connection, querySeconds, lockMillis, transactionSeconds)) {
                return work.run(connection, sql);
            }
        })));
    }
    @FunctionalInterface private interface Work<T> { T run(Connection connection, SessionCommandsJdbc sql) throws SQLException; }
}
