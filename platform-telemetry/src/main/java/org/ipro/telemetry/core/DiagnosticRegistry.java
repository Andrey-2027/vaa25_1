package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.ipro.telemetry.api.TraceService.TraceWindow;
import org.ipro.telemetry.api.RegistryReader;

/** Internal registry contract. The caller owns the connection and transaction. */
interface DiagnosticRegistry {

    // dbTime is sampled by the selected dialect during the same exchange.
    boolean publishInstance(Connection connection, int timeout, InstanceSnapshot snapshot, Instant dbTime)
            throws SQLException;

    boolean publishSession(Connection connection, int timeout, SessionSnapshot snapshot, Instant dbTime)
            throws SQLException;

    // These operations follow a successful UP publication holding this run's owner row in the same transaction.
    void publishActiveSessions(Connection connection, int timeout, List<SessionSnapshot> snapshots, Instant dbTime)
            throws SQLException;

    void publishTraceApplications(Connection connection, int timeout, List<SessionSnapshot> snapshots) throws SQLException;

    List<UUID> readActiveSessionKeys(Connection connection, int timeout, UUID runId, UUID after, int limit)
            throws SQLException;

    void endActiveSessions(Connection connection, int timeout, UUID runId, List<UUID> keys, Instant dbTime,
                           long version) throws SQLException;

    void endOwnedSessions(Connection connection, int timeout, UUID runId, Instant dbTime) throws SQLException;

    List<InstanceRow> readInstances(Connection connection, int timeout, int offset, int limit) throws SQLException;

    List<SessionRow> readSessions(Connection connection, int timeout, UUID runId, int offset, int limit)
            throws SQLException;

    List<InstanceRow> readSnapshotInstances(Connection connection, int timeout, RegistryReader.Request request,
                                          Instant cutoff, int limit) throws SQLException;

    List<SessionRow> readSnapshotSessions(Connection connection, int timeout, RegistryReader.Request request,
                                        Instant cutoff, int limit) throws SQLException;

    List<TraceWindow> readTraceWindows(Connection connection, int timeout, Instant dbTime) throws SQLException;

    int deleteExpiredSessions(Connection connection, int timeout, Instant cutoff, int limit) throws SQLException;

    int deleteExpiredEmptyInstances(Connection connection, int timeout, Instant cutoff, int limit)
            throws SQLException;

    enum InstanceState { UP, STOPPED }

    enum SessionState { ACTIVE, CLOSING, ENDED }

    record InstanceSnapshot(UUID runId, String instanceId, TelemetryRunIdentity.Kind kind, String computer, long pid,
                            Integer port, String build, int protocolVersion, String capabilities, InstanceState state,
                            int queueDepth, long droppedEvents, long writeErrors, Long clockAgeMs, long version,
                            Integer runningCount, String operationDetails) { }

    record SessionSnapshot(UUID sessionKey, UUID runId, String userId, Instant loginAt, Instant lastActionAt,
                           Instant lastBrowserAt, String activeForm, int runningCount, String operationDetails,
                           Integer slowCount15m, Integer errorCount15m, SessionState state, String endReason,
                           long version, UUID appliedTraceWindowId, Instant appliedTraceUntil, Instant traceAppliedAt) {
        SessionSnapshot(UUID sessionKey, UUID runId, String userId, Instant loginAt, Instant lastActionAt,
                        Instant lastBrowserAt, String activeForm, int runningCount, String operationDetails,
                        Integer slowCount15m, Integer errorCount15m, SessionState state, String endReason, long version) {
            this(sessionKey, runId, userId, loginAt, lastActionAt, lastBrowserAt, activeForm, runningCount,
                    operationDetails, slowCount15m, errorCount15m, state, endReason, version, null, null, null);
        }
    }

    record InstanceRow(InstanceSnapshot snapshot, Instant registeredAt, Instant heartbeatAt, Instant endedAt) { }

    record SessionRow(SessionSnapshot snapshot, Instant stateChangedAt, Instant publishedAt) { }
}
