package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.ipro.telemetry.api.TraceService.TraceWindow;

/**
 * JDBC operations shared by the PostgreSQL and H2 registry adapters.
 * The caller owns the connection, transaction and statement timeout.
 */
final class DiagnosticRegistryJdbc implements DiagnosticRegistry {

    private static final String INSTANCE_COLUMNS = """
            run_id, instance_id, kind, computer, pid, port, build, protocol_version, capabilities,
            registered_at, heartbeat_at, state, ended_at, queue_depth, dropped_events, write_errors,
            clock_age_ms, snapshot_version, running_count, operation_details
            """;
    private static final String SESSION_COLUMNS = """
            session_key, run_id, user_id, login_at, last_action_at, last_browser_at, active_form, running_count,
            operation_details, slow_count_15m, error_count_15m, state, state_changed_at, end_reason, snapshot_version,
            published_at
            """;
    private static final String INSTANCE_UPDATE = """
            UPDATE diag_instance SET instance_id = ?, kind = ?, computer = ?, pid = ?, port = ?, build = ?,
                protocol_version = ?, capabilities = ?, heartbeat_at = ?, state = ?, ended_at = ?, queue_depth = ?,
                dropped_events = ?, write_errors = ?, clock_age_ms = ?, snapshot_version = ?,
                running_count = ?, operation_details = ?
            WHERE run_id = ? AND snapshot_version < ? AND state = 'UP'
            """;
    private static final String SESSION_UPDATE = """
            UPDATE diag_session SET last_action_at = ?, last_browser_at = ?, active_form = ?, running_count = ?,
                operation_details = ?, slow_count_15m = ?, error_count_15m = ?,
                state_changed_at = CASE WHEN state <> ? THEN ? ELSE state_changed_at END,
                state = ?, end_reason = ?, snapshot_version = ?, published_at = ?
            WHERE session_key = ? AND run_id = ? AND user_id = ? AND snapshot_version < ? AND state IN (%s)
            """;
    private static final String INSTANCE_PAGE = "SELECT " + INSTANCE_COLUMNS + """
            FROM diag_instance ORDER BY run_id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY
            """;
    private static final String SESSION_PAGE = "SELECT " + SESSION_COLUMNS + """
            FROM diag_session WHERE run_id = ? ORDER BY session_key OFFSET ? ROWS FETCH NEXT ? ROWS ONLY
            """;
    private static final String ACTIVE_SESSION_KEYS = """
            SELECT session_key FROM diag_session WHERE run_id = ? AND state = 'ACTIVE'
            """;
    private static final String KEY_PAGE_END = " ORDER BY session_key FETCH FIRST ? ROWS ONLY";
    private static final String EXPIRED_SESSION = """
            state_changed_at < ? AND (state = 'ENDED' OR EXISTS (
                SELECT 1 FROM diag_instance i WHERE i.run_id = diag_session.run_id AND i.heartbeat_at < ?))
            """;
    private static final String EXPIRED_INSTANCE = """
            heartbeat_at < ? AND NOT EXISTS (SELECT 1 FROM diag_session s WHERE s.run_id = diag_instance.run_id)
            """;
    private static final String DELETE_INSTANCES = """
            DELETE FROM diag_instance WHERE %s AND run_id IN (
                SELECT run_id FROM diag_instance WHERE %s ORDER BY run_id FETCH FIRST ? ROWS ONLY)
            """.formatted(EXPIRED_INSTANCE, EXPIRED_INSTANCE);

    private final String instanceInsert;
    private final String sessionInsert;
    private final boolean duplicateKeyAbortsTransaction;

    DiagnosticRegistryJdbc(String instanceConflictClause, String sessionConflictClause,
                           boolean duplicateKeyAbortsTransaction) {
        instanceInsert = "INSERT INTO diag_instance (" + INSTANCE_COLUMNS + ") "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " + instanceConflictClause;
        sessionInsert = "INSERT INTO diag_session (" + SESSION_COLUMNS + ") "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " + sessionConflictClause;
        this.duplicateKeyAbortsTransaction = duplicateKeyAbortsTransaction;
    }

    @Override
    public boolean publishInstance(Connection connection, int timeout, InstanceSnapshot snapshot, Instant dbTime)
            throws SQLException {
        var now = utc(dbTime);
        var endedAt = snapshot.state() == InstanceState.STOPPED ? now : null;
        var update = new Object[] {snapshot.instanceId(), snapshot.kind().name(), snapshot.computer(), snapshot.pid(),
                snapshot.port(), snapshot.build(), snapshot.protocolVersion(), snapshot.capabilities(), now,
                snapshot.state().name(), endedAt, snapshot.queueDepth(), snapshot.droppedEvents(),
                snapshot.writeErrors(), snapshot.clockAgeMs(), snapshot.version(), snapshot.runningCount(),
                snapshot.operationDetails(), snapshot.runId(), snapshot.version()};
        var insert = new Object[] {snapshot.runId(), snapshot.instanceId(), snapshot.kind().name(), snapshot.computer(),
                snapshot.pid(), snapshot.port(), snapshot.build(), snapshot.protocolVersion(), snapshot.capabilities(),
                now, now, snapshot.state().name(), endedAt, snapshot.queueDepth(), snapshot.droppedEvents(),
                snapshot.writeErrors(), snapshot.clockAgeMs(), snapshot.version(), snapshot.runningCount(),
                snapshot.operationDetails()};
        return publish(connection, timeout, INSTANCE_UPDATE, update, instanceInsert, insert);
    }

    @Override
    public boolean publishSession(Connection connection, int timeout, SessionSnapshot snapshot, Instant dbTime)
            throws SQLException {
        // Serialize session writes with shutdown and cleanup of this run.
        var owner = query(connection, timeout, "SELECT state FROM diag_instance WHERE run_id = ? FOR UPDATE",
                row -> row.getString(1), snapshot.runId());
        if (!owner.equals(List.of(InstanceState.UP.name()))) {
            return false;
        }
        String previousStates = switch (snapshot.state()) {
            case ACTIVE -> "'ACTIVE'";
            case REVOKED -> "'ACTIVE', 'REVOKED'";
            case CLOSING, ENDED -> "'ACTIVE', 'REVOKED', 'CLOSING'";
        };
        var now = utc(dbTime);
        return publish(connection, timeout, SESSION_UPDATE.formatted(previousStates), sessionUpdate(snapshot, now),
                sessionInsert, sessionInsert(snapshot, now));
    }

    @Override
    public void publishActiveSessions(Connection connection, int timeout, List<SessionSnapshot> snapshots, Instant dbTime)
            throws SQLException {
        if (snapshots.isEmpty()) return;
        var now = utc(dbTime);
        int[] updated;
        try (var statement = connection.prepareStatement(SESSION_UPDATE.formatted("'ACTIVE'"))) {
            statement.setQueryTimeout(timeout);
            for (SessionSnapshot snapshot : snapshots) {
                bindValues(statement, sessionUpdate(snapshot, now));
                statement.addBatch();
            }
            updated = statement.executeBatch();
        }
        for (int index = 0; index < updated.length; index++) {
            if (updated[index] == Statement.EXECUTE_FAILED) {
                throw new SQLException("Registry session batch failed");
            }
            if (updated[index] <= 0) {
                // The same owner is already locked. A conflict belongs to an existing fenced row.
                insertIfAbsent(connection, timeout, sessionInsert, sessionInsert(snapshots.get(index), now));
            }
        }
    }

    @Override
    public List<UUID> readActiveSessionKeys(Connection connection, int timeout, UUID runId, UUID after, int limit)
            throws SQLException {
        return after == null
                ? query(connection, timeout, ACTIVE_SESSION_KEYS + KEY_PAGE_END, row -> row.getObject(1, UUID.class),
                        runId, limit)
                : query(connection, timeout, ACTIVE_SESSION_KEYS + " AND session_key > ?" + KEY_PAGE_END,
                        row -> row.getObject(1, UUID.class), runId, after, limit);
    }

    @Override
    public void endActiveSessions(Connection connection, int timeout, UUID runId, List<UUID> keys, Instant dbTime,
                                  long version) throws SQLException {
        if (keys.isEmpty()) return;
        var parameters = new ArrayList<Object>(keys.size() + 4);
        Collections.addAll(parameters, utc(dbTime), version, runId, version);
        parameters.addAll(keys);
        execute(connection, timeout, """
                UPDATE diag_session SET state = 'ENDED', state_changed_at = ?,
                    end_reason = 'SESSION_CLOSED', snapshot_version = ?
                WHERE run_id = ? AND state = 'ACTIVE' AND snapshot_version < ? AND session_key IN (
                """ + placeholders(keys.size()) + ")", parameters.toArray());
    }

    private static Object[] sessionUpdate(SessionSnapshot snapshot, OffsetDateTime now) {
        var state = snapshot.state().name();
        return new Object[] {utc(snapshot.lastActionAt()), utc(snapshot.lastBrowserAt()), snapshot.activeForm(),
                snapshot.runningCount(), snapshot.operationDetails(), snapshot.slowCount15m(), snapshot.errorCount15m(),
                state, now, state, snapshot.endReason(), snapshot.version(), now, snapshot.sessionKey(), snapshot.runId(),
                snapshot.userId(), snapshot.version()};
    }

    private static Object[] sessionInsert(SessionSnapshot snapshot, OffsetDateTime now) {
        return new Object[] {snapshot.sessionKey(), snapshot.runId(), snapshot.userId(), utc(snapshot.loginAt()),
                utc(snapshot.lastActionAt()), utc(snapshot.lastBrowserAt()), snapshot.activeForm(),
                snapshot.runningCount(), snapshot.operationDetails(), snapshot.slowCount15m(), snapshot.errorCount15m(),
                snapshot.state().name(), now, snapshot.endReason(), snapshot.version(), now};
    }

    @Override
    public void endOwnedSessions(Connection connection, int timeout, UUID runId, Instant dbTime) throws SQLException {
        execute(connection, timeout, """
                UPDATE diag_session SET state = 'ENDED', state_changed_at = ?,
                    end_reason = COALESCE(end_reason, 'INSTANCE_STOPPED'), snapshot_version = snapshot_version + 1
                WHERE run_id = ? AND state <> 'ENDED'
                """, utc(dbTime), runId);
    }

    private boolean publish(Connection connection, int timeout, String updateSql, Object[] update,
                            String insertSql, Object[] insert) throws SQLException {
        if (execute(connection, timeout, updateSql, update) == 1) {
            return true;
        }
        if (insertIfAbsent(connection, timeout, insertSql, insert)) {
            return true;
        }
        // A simultaneous first publication may have inserted a lower version after the first UPDATE.
        return execute(connection, timeout, updateSql, update) == 1;
    }

    private boolean insertIfAbsent(Connection connection, int timeout, String sql, Object[] values) throws SQLException {
        try {
            return execute(connection, timeout, sql, values) == 1;
        } catch (SQLException failure) {
            // H2 can continue after a duplicate primary key. PostgreSQL must avoid the error via ON CONFLICT.
            if (duplicateKeyAbortsTransaction || !"23505".equals(failure.getSQLState())) {
                throw failure;
            }
            return false;
        }
    }

    @Override
    public List<InstanceRow> readInstances(Connection connection, int timeout, int offset, int limit) throws SQLException {
        return query(connection, timeout, INSTANCE_PAGE, row -> new InstanceRow(
                new InstanceSnapshot(row.getObject("run_id", UUID.class), row.getString("instance_id"),
                        TelemetryRunIdentity.Kind.valueOf(row.getString("kind")), row.getString("computer"),
                        row.getLong("pid"), row.getObject("port", Integer.class), row.getString("build"),
                        row.getInt("protocol_version"), row.getString("capabilities"),
                        InstanceState.valueOf(row.getString("state")), row.getInt("queue_depth"),
                        row.getLong("dropped_events"), row.getLong("write_errors"),
                        row.getObject("clock_age_ms", Long.class), row.getLong("snapshot_version"),
                        row.getObject("running_count", Integer.class), row.getString("operation_details")),
                instant(row, "registered_at"), instant(row, "heartbeat_at"), instant(row, "ended_at")), offset, limit);
    }

    @Override
    public List<SessionRow> readSessions(Connection connection, int timeout, UUID runId, int offset, int limit)
            throws SQLException {
        return query(connection, timeout, SESSION_PAGE, row -> new SessionRow(
                new SessionSnapshot(row.getObject("session_key", UUID.class), row.getObject("run_id", UUID.class),
                        row.getString("user_id"), instant(row, "login_at"), instant(row, "last_action_at"),
                        instant(row, "last_browser_at"), row.getString("active_form"), row.getInt("running_count"),
                        row.getString("operation_details"), row.getObject("slow_count_15m", Integer.class),
                        row.getObject("error_count_15m", Integer.class), SessionState.valueOf(row.getString("state")),
                        row.getString("end_reason"), row.getLong("snapshot_version")),
                instant(row, "state_changed_at"), instant(row, "published_at")), runId, offset, limit);
    }

    @Override
    public List<TraceWindow> readTraceWindows(Connection connection, int timeout, Instant dbTime) throws SQLException {
        return query(connection, timeout, """
                SELECT user_id, MIN(trace_until) AS trace_until
                FROM trace_settings WHERE trace_until > ? GROUP BY user_id ORDER BY user_id
                """, row -> new TraceWindow(row.getString("user_id"), instant(row, "trace_until")), utc(dbTime));
    }

    @Override
    public int deleteExpiredSessions(Connection connection, int timeout, Instant cutoff, int limit) throws SQLException {
        var time = utc(cutoff);
        var candidates = query(connection, timeout, "SELECT session_key, run_id FROM diag_session WHERE "
                        + EXPIRED_SESSION + " ORDER BY session_key FETCH FIRST ? ROWS ONLY",
                row -> new SessionKey(row.getObject(1, UUID.class), row.getObject(2, UUID.class)), time, time, limit);
        if (candidates.isEmpty()) {
            return 0;
        }
        var owners = candidates.stream().map(SessionKey::runId).distinct().toArray();
        // Lock in parent order, then recheck expiry after any heartbeat which won the lock.
        query(connection, timeout, "SELECT run_id FROM diag_instance WHERE run_id IN (" + placeholders(owners.length)
                + ") ORDER BY run_id FOR UPDATE", row -> row.getObject(1, UUID.class), owners);
        var parameters = new ArrayList<Object>(candidates.size() + 2);
        parameters.add(time);
        parameters.add(time);
        candidates.forEach(candidate -> parameters.add(candidate.sessionKey()));
        return execute(connection, timeout, "DELETE FROM diag_session WHERE " + EXPIRED_SESSION + " AND session_key IN ("
                + placeholders(candidates.size()) + ")", parameters.toArray());
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private record SessionKey(UUID sessionKey, UUID runId) { }

    @Override
    public int deleteExpiredEmptyInstances(Connection connection, int timeout, Instant cutoff, int limit)
            throws SQLException {
        return execute(connection, timeout, DELETE_INSTANCES, utc(cutoff), utc(cutoff), limit);
    }

    private static int execute(Connection connection, int timeout, String sql, Object... values) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            bind(statement, timeout, values);
            return statement.executeUpdate();
        }
    }

    private static <T> List<T> query(Connection connection, int timeout, String sql, RowReader<T> reader,
                                     Object... values) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            bind(statement, timeout, values);
            try (var rows = statement.executeQuery()) {
                var result = new ArrayList<T>();
                while (rows.next()) {
                    result.add(reader.read(rows));
                }
                return List.copyOf(result);
            }
        }
    }

    private static void bind(PreparedStatement statement, int timeout, Object[] values) throws SQLException {
        statement.setQueryTimeout(timeout);
        bindValues(statement, values);
    }

    private static void bindValues(PreparedStatement statement, Object[] values) throws SQLException {
        for (int index = 0; index < values.length; index++) {
            statement.setObject(index + 1, values[index]);
        }
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }

    private interface RowReader<T> {
        T read(ResultSet row) throws SQLException;
    }

}
