package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.ipro.telemetry.api.SessionKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Policy and SECURITY share one database transaction/connection; also backs login admission reads. */
public final class MaintenancePolicyServiceImpl implements MaintenancePolicyService {
    private static final Logger LOG = LoggerFactory.getLogger("ipro.telemetry.maintenance");
    private final JdbcTemplate jdbc;
    private final DbClock clock;
    private final EventSink auditSink;
    private final boolean enabled;
    private final int querySeconds, lockMillis, transactionSeconds;
    private final TransactionTemplate transaction;

    public MaintenancePolicyServiceImpl(JdbcTemplate jdbc, DbClock clock, EventSink auditSink, boolean enabled,
                                        int querySeconds, int lockMillis, int transactionSeconds) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.clock = Objects.requireNonNull(clock);
        this.auditSink = auditSink;
        this.enabled = enabled;
        if (querySeconds < 1 || lockMillis < 1 || lockMillis >= querySeconds * 1000L || transactionSeconds < querySeconds)
            throw new IllegalArgumentException("Invalid maintenance policy timeouts");
        this.querySeconds = querySeconds;
        this.lockMillis = lockMillis;
        this.transactionSeconds = transactionSeconds;
        var manager = new JdbcTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        manager.setRollbackOnCommitFailure(true);
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(transactionSeconds);
    }

    @Override public boolean enabled() { return enabled; }

    @Override public MaintenancePolicy read() {
        requireAdmin();
        return execute((connection, sql) -> sql.readRequired(connection, querySeconds));
    }

    public MaintenanceAdmissionGate.Decision check(boolean admin) {
        if (!enabled || admin) {
            return MaintenanceAdmissionGate.Decision.allow();
        }
        try {
            var policy = execute((connection, sql) -> sql.readRequired(connection, querySeconds));
            if (policy == null || policy.mode() == null) {
                LOG.warn("Maintenance policy admission unavailable: empty policy result");
                return MaintenanceAdmissionGate.Decision.unavailable();
            }
            return switch (policy.mode()) {
                case OPEN -> MaintenanceAdmissionGate.Decision.allow();
                case LOGIN_BLOCKED -> MaintenanceAdmissionGate.Decision.blocked(policy.reason());
            };
        } catch (RuntimeException failure) {
            LOG.warn("Maintenance policy admission check failed; rejecting non-admin login ({})",
                    failure.getClass().getSimpleName(), failure);
            return MaintenanceAdmissionGate.Decision.unavailable();
        }
    }

    @Override public MaintenancePolicy change(long expectedVersion, MaintenancePolicy.Mode mode, String reason) {
        String actor = requireAdmin();
        if (reason == null || reason.isBlank() || reason.length() > 500)
            throw new IllegalArgumentException("A maintenance reason of 1..500 characters is required");
        String normalized = reason.strip();
        new MaintenancePolicy(mode, expectedVersion, actor, Instant.EPOCH, normalized);
        if (auditSink == null || auditSink.isNoop()) throw new AuditUnavailableException(null);
        UUID requestId = UUID.randomUUID();
        UUID actorSession = SessionKeys.current();
        var prepared = new AtomicBoolean();
        try {
            return execute((connection, sql) -> {
                var before = sql.readRequired(connection, querySeconds);
                if (before.version() != expectedVersion)
                    throw new VersionConflictException(expectedVersion, before.version());
                var changed = sql.compareAndSet(connection, querySeconds, expectedVersion, mode, actor, normalized);
                if (changed.isEmpty()) throw new VersionConflictException(expectedVersion,
                        sql.readRequired(connection, querySeconds).version());
                var after = changed.orElseThrow();
                try {
                    if (!auditSink.acceptSecurityInCurrentTransaction(
                            MaintenanceControlAudit.changed(requestId, actorSession, before, after)))
                        throw new AuditUnavailableException(null);
                } catch (AuditUnavailableException unavailable) { throw unavailable; }
                catch (RuntimeException failure) { throw new AuditUnavailableException(failure); }
                prepared.set(true);
                return after;
            });
        } catch (RuntimeException failure) {
            if (prepared.get()) throw new OutcomeUnknownException(requestId, failure);
            throw failure;
        }
    }

    private String requireAdmin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
                || auth.getAuthorities().stream().noneMatch(role -> "ROLE_ADMIN".equals(role.getAuthority())))
            throw new AccessDeniedException("Maintenance policy management requires ROLE_ADMIN");
        if (!enabled) throw new UnsupportedOperationException("Maintenance policy management is disabled");
        String actor = auth.getName();
        if (actor == null || actor.isBlank() || actor.length() > 64) throw new AccessDeniedException("Invalid maintenance actor");
        return actor;
    }

    private <T> T execute(Work<T> work) {
        return TelemetryGuard.insideLogging(() -> transaction.execute(status -> jdbc.execute((ConnectionCallback<T>) connection -> {
            var dialect = clock.dialect(connection);
            var sql = dialect.requireMaintenancePolicy();
            RegistryConnections.limitNetworkWait(connection, transactionSeconds);
            try (var scope = dialect.registryTimeouts().configure(connection, querySeconds, lockMillis, transactionSeconds)) {
                return work.run(connection, sql);
            }
        })));
    }

    @FunctionalInterface private interface Work<T> { T run(Connection connection, MaintenancePolicyJdbc sql) throws SQLException; }
}
