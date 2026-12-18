package org.ipro.telemetry.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.core.TraceServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** Execute the delivered migration scripts, including upgrade/replay and the protocol boundary. */
class TraceWindowsSchemaIT {
    @Test void h2Upgrade() throws Exception { try (var db = h2()) { verify(db); } }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlUpgrade() throws Exception { try (var db = postgres()) { verify(db); } }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlIncompleteWindowRollsBackCutover() throws Exception {
        try (var db = postgres()) {
            db.legacy("alice", 5);
            db.legacy("bob", 5); db.legacy("bob", 2);
            db.script("prepare");
            UUID session = UUID.randomUUID();
            db.jdbc.update("UPDATE trace_settings SET scope_type='SESSION',scope_key=?,run_id=?,session_key=? WHERE user_id='alice'",
                    "SESSION:" + session, UUID.randomUUID(), session);
            var before = db.jdbc.queryForList("SELECT * FROM trace_settings ORDER BY id");
            assertThatThrownBy(() -> db.script("finalize")).isInstanceOf(RuntimeException.class);
            db.jdbc.execute("ROLLBACK");
            assertThat(db.jdbc.queryForList("SELECT * FROM trace_settings ORDER BY id")).isEqualTo(before);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE user_id='bob'", Integer.class)).isEqualTo(2);
            // Failed cutover has not made the legacy path unusable.
            db.legacy("bob", 5);
        }
    }

    private void verify(Fixture db) throws Exception {
        var oldContext = SecurityContextHolder.getContext();
        try {
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
            SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "operator", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            var service = new TraceServiceImpl(db.jdbc, () -> mock(EventSink.class), true);
            // P38: unchanged service works on the unextended schema.
            service.startTrace("old-api", 1); service.stopTrace("old-api");
            db.legacy("alice", 10); db.legacy("alice", 2); db.legacy("alice", 2);
            db.legacy("*", 5); db.legacy("*", 8);
            db.legacy("Иван", 4); db.legacy("иван", 4);
            db.legacy("е\u0308", 4); db.legacy("ё", 4);
            db.legacy("Ж".repeat(64), 4);
            String payload = "{\"schemaVersion\":1,\"frames\":[\"старое TRACE\"]}";
            db.jdbc.update("INSERT INTO operation_log(event_type,payload) VALUES ('TRACE',?),('ERROR',?)", payload, payload);
            var history = db.jdbc.queryForList("SELECT * FROM operation_log ORDER BY id");
            var legacyRows = db.jdbc.queryForList("SELECT * FROM trace_settings ORDER BY id");
            var winner = db.jdbc.queryForMap("SELECT id,user_id,trace_until,created_at,created_by FROM trace_settings WHERE user_id='alice' ORDER BY trace_until,id FETCH FIRST 1 ROW ONLY");
            db.script("prepare"); db.script("prepare");
            assertThat(db.jdbc.queryForList("SELECT id,user_id,trace_until,created_at,created_by FROM trace_settings ORDER BY id"))
                    .isEqualTo(legacyRows);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE window_id IS NOT NULL", Integer.class)).isZero();
            // Phase A remains compatible with the real old INSERT/DELETE paths.
            service.startTrace("phase-a", 1); service.stopTrace("phase-a");
            db.script("finalize");
            var migrated = db.jdbc.queryForList("SELECT * FROM trace_settings ORDER BY id");
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE scope_type='ALL' AND scope_key='ALL' AND user_id='*'", Integer.class)).isEqualTo(1);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE scope_type='USER'", Integer.class)).isEqualTo(6);
            assertThat(db.jdbc.queryForObject("SELECT trace_until FROM trace_settings WHERE scope_key='USER:alice'", OffsetDateTime.class))
                    .isEqualTo(db.base.plusMinutes(2));
            assertThat(db.jdbc.queryForMap("SELECT id,user_id,trace_until,created_at,created_by FROM trace_settings WHERE scope_key='USER:alice'"))
                    .isEqualTo(winner);
            assertThat(db.jdbc.queryForList("SELECT window_id FROM trace_settings", UUID.class)).doesNotContainNull().doesNotHaveDuplicates();
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings WHERE run_id IS NOT NULL OR session_key IS NOT NULL", Integer.class)).isZero();
            // Replaying both phases must not generate new IDs or change any history/metadata.
            db.script("prepare"); db.script("finalize");
            assertThat(db.jdbc.queryForList("SELECT * FROM trace_settings ORDER BY id")).isEqualTo(migrated);
            assertThat(db.jdbc.queryForList("SELECT id,event_type,payload FROM operation_log ORDER BY id")).isEqualTo(history);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM operation_log WHERE trace_window_id IS NOT NULL", Integer.class)).isZero();

            UUID run = UUID.randomUUID(), session = UUID.randomUUID(), window = UUID.randomUUID();
            db.window("SESSION", "SESSION:" + session, "alice", window, run, session);
            // Real constraints: duplicate scope, null IDs, malformed/mismatched addresses and scope keys.
            assertThatThrownBy(() -> db.window("SESSION", "SESSION:" + session, "alice", UUID.randomUUID(), run, session)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("USER", "USER:alice", "alice", UUID.randomUUID(), null, null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("SESSION", "SESSION:" + UUID.randomUUID(), "alice", UUID.randomUUID(), null, session)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("SESSION", "SESSION:wrong", "alice", UUID.randomUUID(), run, session)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("USER", "USER:wrong", "other", UUID.randomUUID(), null, null)).isInstanceOf(RuntimeException.class);
            db.jdbc.update("DELETE FROM trace_settings WHERE scope_type='ALL'");
            assertThatThrownBy(() -> db.window("ALL", "ALL", "other", UUID.randomUUID(), null, null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("USER", "USER:new", "new", null, null, null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("USER", "USER:new", "new", UUID.randomUUID(), run, null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("OTHER", "OTHER", "new", UUID.randomUUID(), null, null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.window("USER", null, "new", UUID.randomUUID(), null, null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.legacy("no-longer-allowed", 1)).isInstanceOf(RuntimeException.class);

            db.jdbc.update("INSERT INTO operation_log(event_type,payload,trace_window_id) VALUES ('TRACE',?,?)", payload, window);
            db.script("finalize");
            assertThat(db.jdbc.queryForObject("SELECT window_id FROM trace_settings WHERE session_key=?", UUID.class, session)).isEqualTo(window);
            // Retention of operational rows cannot remove journal evidence (no FK to windows/sessions).
            db.jdbc.update("DELETE FROM trace_settings");
            assertThat(db.jdbc.queryForObject("SELECT trace_window_id FROM operation_log WHERE trace_window_id IS NOT NULL", UUID.class)).isEqualTo(window);
        } finally { SecurityContextHolder.setContext(oldContext); }
    }

    private static Fixture h2() throws Exception {
        return new Fixture(new DriverManagerDataSource("jdbc:h2:mem:trace_windows_" + UUID.randomUUID()
                + ";DATABASE_TO_LOWER=TRUE", "sa", ""), false);
    }
    private static Fixture postgres() throws Exception {
        return new Fixture(new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")), true);
    }
    private static final class Fixture implements AutoCloseable {
        private final Connection connection;
        private final JdbcTemplate jdbc;
        private final boolean postgres;
        private final String schema = "trace_windows_" + UUID.randomUUID().toString().replace("-", "");
        private final OffsetDateTime base = OffsetDateTime.parse("2026-12-12T10:00:00Z");
        Fixture(DriverManagerDataSource source, boolean postgres) throws Exception {
            this.postgres = postgres; connection = source.getConnection();
            try (var statement = connection.createStatement()) { statement.execute("CREATE SCHEMA " + schema); }
            connection.setSchema(schema);
            jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("CREATE TABLE trace_settings(id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,user_id varchar(64) NOT NULL,"
                    + "trace_until timestamp with time zone NOT NULL,created_at timestamp with time zone NOT NULL,created_by varchar(64))");
            jdbc.execute("CREATE TABLE operation_log(id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,event_type varchar(32) NOT NULL,payload text)");
        }
        void legacy(String user, int minutes) {
            jdbc.update("INSERT INTO trace_settings(user_id,trace_until,created_at,created_by) VALUES (?,?,?,?)", user, base.plusMinutes(minutes), base, "legacy");
        }
        void window(String scope, String key, String user, UUID window, UUID run, UUID session) {
            jdbc.update("INSERT INTO trace_settings(scope_type,scope_key,user_id,window_id,run_id,session_key,trace_until,created_at,created_by) VALUES (?,?,?,?,?,?,?,?,?)",
                    scope, key, user, window, run, session, base.plusMinutes(10), base, "operator");
        }
        void script(String phase) throws Exception {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("scripts/telemetry-trace-windows-" + phase
                    + (postgres ? "-postgresql.sql" : "-h2.sql")));
        }
        @Override public void close() throws Exception {
            try {
                if (postgres) jdbc.execute("ROLLBACK");
                if (!connection.getAutoCommit()) { connection.rollback(); connection.setAutoCommit(true); }
                connection.setSchema("public");
                try (var statement = connection.createStatement()) { statement.execute("DROP SCHEMA " + schema + " CASCADE"); }
            } finally { connection.close(); }
        }
    }
}
