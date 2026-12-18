package org.ipro.telemetry.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.ipro.telemetry.api.RegistryReader;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** RegistryReader implementation; applications depend on its neutral API, not this implementation. */
public final class RegistryReadService implements RegistryReader {
    private final DataSource source;
    private final JdbcTemplate jdbc;
    private final DbClock clock;
    private final boolean enabled;
    private final Duration hideAfter;
    private final int maximumRows;
    private final int querySeconds;
    private final int lockMillis;
    private final int transactionSeconds;
    private final boolean traceApplications;

    public RegistryReadService(DataSource source, DbClock clock, boolean enabled, Duration hideAfter,
                               int maximumRows, int querySeconds, int lockMillis, int transactionSeconds) {
        this(source, clock, enabled, hideAfter, maximumRows, querySeconds, lockMillis, transactionSeconds, false);
    }
    public RegistryReadService(DataSource source, DbClock clock, boolean enabled, Duration hideAfter,
                               int maximumRows, int querySeconds, int lockMillis, int transactionSeconds, boolean traceApplications) {
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.hideAfter = Objects.requireNonNull(hideAfter, "hideAfter");
        if (hideAfter.isNegative() || hideAfter.isZero() || maximumRows < 1 || maximumRows > 5000
                || lockMillis <= 0 || querySeconds <= 0 || transactionSeconds <= 0
                || lockMillis >= 1000L * querySeconds || querySeconds > transactionSeconds) {
            throw new IllegalArgumentException("Invalid registry read limits or timeouts");
        }
        this.jdbc = new JdbcTemplate(source);
        this.enabled = enabled;
        this.maximumRows = maximumRows;
        this.querySeconds = querySeconds;
        this.lockMillis = lockMillis;
        this.transactionSeconds = transactionSeconds;
        this.traceApplications = traceApplications;
    }

    @Override
    public Snapshot read(Request request) {
        requireAdmin();
        Objects.requireNonNull(request, "request");
        if (!enabled) return new Snapshot(Availability.DISABLED, null, request, List.of(), List.of());
        return TelemetryGuard.insideLogging(() -> readSnapshot(request));
    }

    private Snapshot readSnapshot(Request request) {
        var dialect = clock.dialect();
        var transaction = dialect.requireRegistryReadPolicy().template(source);
        transaction.setTimeout(transactionSeconds);
        return transaction.execute(status -> jdbc.execute((ConnectionCallback<Snapshot>) connection -> {
            RegistryConnections.limitNetworkWait(connection, transactionSeconds);
            var holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(source);
            var registry = dialect.requireRegistry(traceApplications);
            try (var scope = dialect.registryTimeouts().configure(connection, querySeconds, lockMillis, transactionSeconds)) {
                Instant now;
                try (var statement = connection.createStatement()) {
                    statement.setQueryTimeout(timeout(holder));
                    now = dialect.clock().read(statement);
                }
                if (now == null) throw new java.sql.SQLException("Empty registry database time");
                Instant cutoff = now.minus(hideAfter);
                var instances = registry.readSnapshotInstances(connection, timeout(holder), request, cutoff, maximumRows + 1);
                if (instances.size() > maximumRows) throw new LimitExceededException(maximumRows);
                var sessions = registry.readSnapshotSessions(connection, timeout(holder), request, cutoff,
                        maximumRows - instances.size() + 1);
                if (instances.size() + sessions.size() > maximumRows) throw new LimitExceededException(maximumRows);
                holder.getTimeToLiveInMillis();
                return new Snapshot(Availability.AVAILABLE, now, request,
                        instances.stream().map(RegistryReadService::instance).toList(),
                        sessions.stream().map(RegistryReadService::session).toList());
            }
        }));
    }

    private int timeout(ConnectionHolder holder) {
        return Math.min(querySeconds, holder.getTimeToLiveInSeconds());
    }

    private static Instance instance(DiagnosticRegistry.InstanceRow row) {
        var value = row.snapshot();
        var capabilities = Arrays.stream(value.capabilities().split(",")).map(String::strip)
                .filter(name -> !name.isEmpty()).collect(Collectors.toUnmodifiableSet());
        return new Instance(value.runId(), value.instanceId(), value.kind().name(), value.computer(), value.pid(),
                value.port(), value.build(), value.protocolVersion(), capabilities, row.registeredAt(), row.heartbeatAt(),
                value.state().name(), row.endedAt(), value.queueDepth(), value.droppedEvents(), value.writeErrors(),
                value.clockAgeMs(), value.version(), value.runningCount(), value.operationDetails());
    }

    private static Session session(DiagnosticRegistry.SessionRow row) {
        var value = row.snapshot();
        return new Session(value.sessionKey(), value.runId(), value.userId(), value.loginAt(), value.lastActionAt(),
                value.lastBrowserAt(), value.activeForm(), value.runningCount(), value.operationDetails(),
                value.slowCount15m(), value.errorCount15m(), value.state().name(), row.stateChangedAt(),
                value.endReason(), value.version(), row.publishedAt(), value.appliedTraceWindowId(),
                value.appliedTraceUntil(), value.traceAppliedAt());
    }

    private static void requireAdmin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
                || "anonymousUser".equals(auth.getPrincipal())
                || auth.getAuthorities().stream().noneMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()))) {
            throw new AccessDeniedException("Registry reading requires ROLE_ADMIN");
        }
    }
}
