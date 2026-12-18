package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.ScopeType;
import org.ipro.telemetry.api.TraceService.Window;

/** JDBC selected by TelemetrySqlDialect. SQL here is shared by PostgreSQL and H2, not a vendor fallback. */
final class TraceWindowsJdbc {
    List<Window> readLegacy(Connection connection, int timeout) throws SQLException {
        try (var query = connection.prepareStatement("SELECT * FROM trace_settings WHERE scope_type IN ('USER','ALL') ORDER BY scope_key")) {
            query.setQueryTimeout(timeout); var result = new ArrayList<Window>();
            try (var rows = query.executeQuery()) { while (rows.next()) result.add(row(rows)); }
            return List.copyOf(result);
        }
    }
    List<Window> read(Connection connection, int timeout, Instant now) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT w.* FROM trace_settings w WHERE w.trace_until > ?
                AND (w.scope_type <> 'SESSION' OR EXISTS (
                    SELECT 1 FROM diag_session s JOIN diag_instance i ON i.run_id=s.run_id
                    WHERE s.session_key=w.session_key AND s.run_id=w.run_id AND s.user_id=w.user_id
                        AND s.state='ACTIVE' AND i.state='UP')) ORDER BY w.scope_key
                """)) {
            query.setQueryTimeout(timeout); query.setObject(1, utc(now));
            List<Window> result = new ArrayList<>();
            try (var rows = query.executeQuery()) { while (rows.next()) result.add(row(rows)); }
            return List.copyOf(result);
        }
    }

    Window find(Connection connection, int timeout, Scope scope) throws SQLException {
        try (var query = connection.prepareStatement("SELECT * FROM trace_settings WHERE scope_key=?")) {
            query.setQueryTimeout(timeout); query.setString(1, scope.key());
            try (var rows = query.executeQuery()) { return rows.next() ? row(rows) : null; }
        }
    }

    boolean liveSession(Connection connection, int timeout, Scope scope) throws SQLException {
        if (scope.type() != ScopeType.SESSION) return true;
        try (var query = connection.prepareStatement("""
                SELECT s.user_id, i.capabilities FROM diag_session s JOIN diag_instance i ON i.run_id=s.run_id
                WHERE s.session_key=? AND s.run_id=? AND s.state='ACTIVE' AND i.state='UP'
                """)) {
            query.setQueryTimeout(timeout); query.setObject(1, scope.sessionKey()); query.setObject(2, scope.runId());
            try (var row = query.executeQuery()) {
                if (!row.next() || !scope.userId().equals(row.getString("user_id"))) return false;
                return java.util.Arrays.stream(java.util.Objects.toString(row.getString("capabilities"), "").split(","))
                        .map(String::trim).anyMatch("SESSION_TRACE"::equals);
            }
        }
    }

    boolean freshSession(Connection connection, int timeout, Scope scope, Instant minimum) throws SQLException {
        if (!liveSession(connection,timeout,scope)) return false;
        try (var query = connection.prepareStatement("""
                SELECT s.published_at,i.heartbeat_at FROM diag_session s JOIN diag_instance i ON i.run_id=s.run_id
                WHERE s.session_key=? AND s.run_id=?
                """)) {
            query.setQueryTimeout(timeout); query.setObject(1,scope.sessionKey()); query.setObject(2,scope.runId());
            try (var row=query.executeQuery()) {
                if (!row.next()) return false;
                var published=instant(row,"published_at"); var heartbeat=instant(row,"heartbeat_at");
                return published != null && heartbeat != null && !published.isBefore(minimum) && !heartbeat.isBefore(minimum);
            }
        }
    }

    int start(Connection connection, int timeout, Window window) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO trace_settings(scope_type,scope_key,window_id,run_id,session_key,user_id,
                    trace_until,created_at,created_by) VALUES (?,?,?,?,?,?,?,?,?)
                """)) {
            insert.setQueryTimeout(timeout);
            var scope = window.scope();
            insert.setString(1, scope.type().name()); insert.setString(2, scope.key()); insert.setObject(3, window.windowId());
            insert.setObject(4, scope.runId()); insert.setObject(5, scope.sessionKey()); insert.setString(6, scope.userId());
            insert.setObject(7, utc(window.traceUntil())); insert.setObject(8, utc(window.createdAt())); insert.setString(9, window.createdBy());
            return insert.executeUpdate();
        }
    }

    int replace(Connection connection, int timeout, Window window, UUID expected) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE trace_settings SET window_id=?,trace_until=?,created_at=?,created_by=?
                WHERE scope_key=? AND window_id=? AND user_id=?
                    AND (run_id=? OR scope_type<>'SESSION')
                """)) {
            update.setQueryTimeout(timeout); update.setObject(1, window.windowId()); update.setObject(2, utc(window.traceUntil()));
            update.setObject(3, utc(window.createdAt())); update.setString(4, window.createdBy()); update.setString(5, window.scope().key());
            update.setObject(6, expected); update.setString(7, window.scope().userId());
            update.setObject(8, window.scope().runId());
            return update.executeUpdate();
        }
    }

    int stop(Connection connection, int timeout, Scope scope, UUID expected) throws SQLException {
        try (var delete = connection.prepareStatement("""
                DELETE FROM trace_settings WHERE scope_key=? AND window_id=? AND user_id=?
                    AND (run_id=? OR scope_type<>'SESSION')
                """)) {
            delete.setQueryTimeout(timeout); delete.setString(1, scope.key()); delete.setObject(2, expected);
            delete.setString(3, scope.userId()); delete.setObject(4, scope.runId());
            return delete.executeUpdate();
        }
    }

    void removeEnded(Connection connection, int timeout, UUID run) throws SQLException {
        try (var delete = connection.prepareStatement("""
                DELETE FROM trace_settings w WHERE w.scope_type='SESSION' AND w.run_id=?
                    AND NOT EXISTS (SELECT 1 FROM diag_session s WHERE s.session_key=w.session_key
                        AND s.run_id=w.run_id AND s.state='ACTIVE')
                """)) {
            delete.setQueryTimeout(timeout); delete.setObject(1, run); delete.executeUpdate();
        }
    }

    private Window row(ResultSet row) throws SQLException {
        return new Window(new Scope(ScopeType.valueOf(row.getString("scope_type")), row.getString("user_id"),
                row.getObject("run_id", UUID.class), row.getObject("session_key", UUID.class)),
                row.getObject("window_id", UUID.class), instant(row, "trace_until"), instant(row, "created_at"), row.getString("created_by"));
    }
    private static Instant instant(ResultSet row, String name) throws SQLException {
        OffsetDateTime value = row.getObject(name, OffsetDateTime.class); return value == null ? null : value.toInstant();
    }
    private static OffsetDateTime utc(Instant time) { return time == null ? null : time.atOffset(ZoneOffset.UTC); }
}
