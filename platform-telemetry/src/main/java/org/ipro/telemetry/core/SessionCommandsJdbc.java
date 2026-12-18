package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import org.ipro.telemetry.api.SessionTerminationService.Command;
import org.ipro.telemetry.api.SessionTerminationService.State;
import org.ipro.telemetry.api.SessionTerminationService.Target;
import org.ipro.telemetry.api.SessionTerminationService.TargetUnavailableException;

/** Product-selected SQL for command admission and owner-only acknowledgements. */
final class SessionCommandsJdbc {
    static final String CAPABILITY = "SESSION_TERMINATION";
    private static final String COLUMNS = "command_id,protocol_version,target_run_id,target_session_key,target_user_id,"
            + "requested_by,requested_by_session_key,reason,created_at,expires_at,state,completed_at,applied_at,result_code,result_message";
    private final String timeSql, userIdentity;
    SessionCommandsJdbc(String timeSql, String userIdentity) { this.timeSql = timeSql; this.userIdentity = userIdentity; }

    TelemetrySqlDialect.WindowTimes times(Connection connection, int timeout, int seconds) throws SQLException {
        try (var query = connection.prepareStatement(timeSql)) {
            query.setQueryTimeout(timeout); query.setInt(1, seconds);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("Missing command database time");
                return new TelemetrySqlDialect.WindowTimes(instant(row, 1), instant(row, 2));
            }
        }
    }
    Command find(Connection connection, int timeout, UUID id) throws SQLException {
        try (var query = connection.prepareStatement("SELECT " + COLUMNS + " FROM diag_command WHERE command_id=? AND command_type='TERMINATE_SESSION'")) {
            query.setQueryTimeout(timeout); query.setObject(1, id);
            try (var row = query.executeQuery()) { return row.next() ? command(row) : null; }
        }
    }
    UUID pending(Connection connection, int timeout, Target target) throws SQLException {
        try (var query = connection.prepareStatement("SELECT command_id FROM diag_command WHERE target_run_id=? AND target_session_key=? AND command_type='TERMINATE_SESSION' AND state='PENDING'")) {
            query.setQueryTimeout(timeout); query.setObject(1, target.runId()); query.setObject(2, target.sessionKey());
            try (var row = query.executeQuery()) { return row.next() ? row.getObject(1, UUID.class) : null; }
        }
    }
    org.ipro.telemetry.api.SessionTerminationService.SessionStatus sessionStatus(Connection connection, int timeout, Target target) throws SQLException {
        try (var query = connection.prepareStatement("SELECT s.state,s.state_changed_at,s.published_at,s.end_reason,s.operation_details FROM diag_session s WHERE s.run_id=? AND s.session_key=? AND " + userIdentity)) {
            query.setQueryTimeout(timeout); query.setObject(1, target.runId()); query.setObject(2, target.sessionKey()); query.setString(3, target.userId());
            try (var row = query.executeQuery()) {
                return row.next() ? new org.ipro.telemetry.api.SessionTerminationService.SessionStatus(row.getString("state"), instant(row,"state_changed_at"), instant(row,"published_at"), row.getString("end_reason"), row.getString("operation_details")) : null;
            }
        }
    }
    String requireTarget(Connection connection, int timeout, Target target, Instant cutoff) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT s.user_id,s.state,s.published_at,i.state AS owner_state,i.heartbeat_at,i.protocol_version,i.capabilities
                FROM diag_session s JOIN diag_instance i ON i.run_id=s.run_id WHERE s.session_key=? AND s.run_id=?
                """)) {
            query.setQueryTimeout(timeout); query.setObject(1, target.sessionKey()); query.setObject(2, target.runId());
            try (var row = query.executeQuery()) {
                if (!row.next() || !target.userId().equals(row.getString("user_id"))) throw new TargetUnavailableException("NOT_FOUND");
                if (!"ACTIVE".equals(row.getString("state")) || !"UP".equals(row.getString("owner_state")))
                    throw new TargetUnavailableException("NOT_ACTIVE");
                var published = instant(row, "published_at"); var heartbeat = instant(row, "heartbeat_at");
                if (published == null || heartbeat == null || published.isBefore(cutoff) || heartbeat.isBefore(cutoff))
                    throw new TargetUnavailableException("STALE");
                String capabilities = row.getString("capabilities");
                if (row.getInt("protocol_version") != 1 || capabilities == null
                        || Arrays.stream(capabilities.split(",")).map(String::strip).noneMatch(CAPABILITY::equals))
                    throw new TargetUnavailableException("UNSUPPORTED");
                return capabilities;
            }
        }
    }
    int insert(Connection connection, int timeout, Command command, Instant cutoff, String capabilities) throws SQLException {
        String sql = "INSERT INTO diag_command(command_type," + COLUMNS + ") SELECT 'TERMINATE_SESSION',?,?,?,?,?,?,?,?,?,?,'PENDING',NULL,NULL,NULL,NULL WHERE EXISTS ("
                + "SELECT 1 FROM diag_session s JOIN diag_instance i ON i.run_id=s.run_id WHERE s.session_key=? AND s.run_id=? AND "
                + userIdentity + " AND s.state='ACTIVE' AND i.state='UP' AND i.protocol_version=1 AND i.capabilities=?"
                + " AND s.published_at>=? AND i.heartbeat_at>=?)";
        try (var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(timeout); int index = 1;
            query.setObject(index++, command.commandId()); query.setInt(index++, command.protocolVersion());
            var target = command.target(); query.setObject(index++, target.runId()); query.setObject(index++, target.sessionKey());
            query.setString(index++, target.userId()); query.setString(index++, command.requestedBy());
            query.setObject(index++, command.requestedBySessionKey()); query.setString(index++, command.reason());
            query.setObject(index++, utc(command.createdAt())); query.setObject(index++, utc(command.expiresAt()));
            query.setObject(index++, target.sessionKey()); query.setObject(index++, target.runId()); query.setString(index++, target.userId());
            query.setString(index++, capabilities); query.setObject(index++, utc(cutoff)); query.setObject(index, utc(cutoff));
            return query.executeUpdate();
        }
    }
    List<Command> pendingForOwner(Connection connection, int timeout, UUID runId, int limit) throws SQLException {
        try (var query = connection.prepareStatement("SELECT " + COLUMNS + " FROM diag_command WHERE target_run_id=? AND command_type='TERMINATE_SESSION' AND state='PENDING' ORDER BY created_at,command_id FETCH FIRST ? ROWS ONLY")) {
            query.setQueryTimeout(timeout); query.setObject(1,runId); query.setInt(2,limit);
            try (var rows = query.executeQuery()) {
                var result = new ArrayList<Command>(); while (rows.next()) result.add(command(rows)); return List.copyOf(result);
            }
        }
    }

    void confirm(Connection connection, int timeout, UUID owner, LocalPresenceRegistry.Termination receipt, Instant now) throws SQLException {
        var command = receipt.command(); var target = command.target();
        if (!owner.equals(target.runId())) throw new SessionCommandProtocolException("Foreign command owner");
        var current = find(connection,timeout,command.commandId());
        if (current == null || !current.target().equals(target) || current.protocolVersion() != command.protocolVersion())
            throw new SessionCommandProtocolException("Command identity changed before acknowledgement");
        if (current.state() != State.PENDING) {
            if (current.state() == receipt.state() && receipt.code().equals(current.resultCode())
                    && java.util.Objects.equals(current.appliedAt(),receipt.revokedAt())) return;
            throw new SessionCommandProtocolException("Command has a conflicting terminal result");
        }
        if (receipt.revokedAt() != null) {
            // This and DONE commit together. Never resurrect ENDED or change another login.
            try (var query = connection.prepareStatement("UPDATE diag_session s SET state=CASE WHEN s.state='ENDED' THEN 'ENDED' ELSE 'CLOSING' END,"
                    + "end_reason='REVOKED',state_changed_at=CASE WHEN s.state='ENDED' THEN s.state_changed_at ELSE ? END WHERE s.run_id=? AND s.session_key=? AND "
                    + userIdentity + " AND s.state IN ('ACTIVE','CLOSING','ENDED')")) {
                query.setQueryTimeout(timeout); query.setObject(1,utc(receipt.revokedAt())); query.setObject(2,owner);
                query.setObject(3,target.sessionKey()); query.setString(4,target.userId()); query.executeUpdate();
            }
        }
        try (var query = connection.prepareStatement("""
                UPDATE diag_command SET state=?,completed_at=?,applied_at=?,result_code=?,result_message='SECURITY_AUDIT_UNCONFIRMED'
                WHERE command_id=? AND target_run_id=? AND target_session_key=? AND protocol_version=?
                    AND command_type='TERMINATE_SESSION' AND state='PENDING'
                """)) {
            query.setQueryTimeout(timeout); query.setString(1,receipt.state().name()); query.setObject(2,utc(now));
            query.setObject(3,receipt.revokedAt() == null ? null : utc(receipt.revokedAt())); query.setString(4,receipt.code());
            query.setObject(5,command.commandId()); query.setObject(6,owner); query.setObject(7,target.sessionKey());
            query.setInt(8,command.protocolVersion());
            if (query.executeUpdate() != 1) throw new SessionCommandProtocolException("Command acknowledgement was rejected");
        }
    }

    void confirmAudit(Connection connection, int timeout, UUID owner, Command expected) throws SQLException {
        var current = find(connection, timeout, expected.commandId());
        if (current == null || !owner.equals(current.target().runId()) || !current.target().equals(expected.target())
                || current.protocolVersion() != expected.protocolVersion() || current.state() != expected.state()
                || !java.util.Objects.equals(current.resultCode(), expected.resultCode())
                || !java.util.Objects.equals(current.appliedAt(), expected.appliedAt())) throw new SessionCommandProtocolException("Audit command identity changed");
        if (current.resultMessage() == null) return;
        try (var query = connection.prepareStatement("UPDATE diag_command SET result_message=NULL WHERE command_id=? AND target_run_id=? AND target_session_key=? AND state=? AND result_message='SECURITY_AUDIT_UNCONFIRMED'")) {
            query.setQueryTimeout(timeout); query.setObject(1, expected.commandId()); query.setObject(2, owner);
            query.setObject(3, expected.target().sessionKey()); query.setString(4, expected.state().name());
            if (query.executeUpdate() != 1) throw new SessionCommandProtocolException("Audit confirmation was rejected");
        }
    }

    private Command command(ResultSet row) throws SQLException {
        return new Command(row.getObject("command_id", UUID.class), row.getInt("protocol_version"),
                new Target(row.getObject("target_run_id", UUID.class), row.getObject("target_session_key", UUID.class), row.getString("target_user_id")),
                row.getString("requested_by"), row.getObject("requested_by_session_key", UUID.class), row.getString("reason"),
                instant(row,"created_at"), instant(row,"expires_at"), State.valueOf(row.getString("state")),
                instant(row,"completed_at"), instant(row,"applied_at"), row.getString("result_code"), row.getString("result_message"));
    }
    private static OffsetDateTime utc(Instant time) { return time.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet row, String name) throws SQLException {
        var value = row.getObject(name, OffsetDateTime.class); return value == null ? null : value.toInstant();
    }
    private static Instant instant(ResultSet row, int index) throws SQLException { return row.getObject(index, OffsetDateTime.class).toInstant(); }
}
