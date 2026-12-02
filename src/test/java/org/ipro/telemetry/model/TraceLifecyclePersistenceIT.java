package org.ipro.telemetry.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.RetentionPurgeJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class TraceLifecyclePersistenceIT {
    @TempDir Path traceDirectory;

    @Test
    void h2RetentionAndExport() throws Exception {
        verify("jdbc:h2:mem:trace_lifecycle_" + UUID.randomUUID() + ";MODE=PostgreSQL", "sa", "");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlRetentionAndExport() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"), System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url, String user, String password) throws Exception {
        var previous = SecurityContextHolder.getContext();
        try (var source = new SingleConnectionDataSource(url, user, password, true)) {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                var script = new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql");
                ScriptUtils.executeSqlScript(connection, script);
                ScriptUtils.executeSqlScript(connection, script);
                return null;
            });
            createLog(jdbc);
            jdbc.execute("CREATE TEMPORARY TABLE trace_settings (id bigint PRIMARY KEY, trace_until timestamp with time zone)");
            jdbc.execute("CREATE TEMPORARY TABLE perf_stats (id bigint PRIMARY KEY, window_start timestamp with time zone)");
            jdbc.execute("CREATE TEMPORARY TABLE entity_change_log (id bigint PRIMARY KEY, changed_at timestamp with time zone)");
            var now = Instant.now();
            var oldFile = traceDirectory.resolve("trace_previous.txt");
            Files.writeString(oldFile, "existing trace");
            jdbc.update("INSERT INTO trace_settings VALUES (1, ?), (2, ?)",
                    Timestamp.from(now.minus(1, ChronoUnit.DAYS)), Timestamp.from(now.plus(1, ChronoUnit.DAYS)));
            jdbc.update("INSERT INTO perf_stats VALUES (1, ?), (2, ?)",
                    Timestamp.from(now.minus(370, ChronoUnit.DAYS)), Timestamp.from(now));
            jdbc.update("INSERT INTO entity_change_log VALUES (1, ?), (2, ?)",
                    Timestamp.from(now.minus(30, ChronoUnit.DAYS)), Timestamp.from(now));
            var payload = """
                    {"schemaVersion":2,"operationId":"op","traceId":"test-trace","spanId":"root","name":"Read.list",
                     "user":"tester","instanceId":"instance","runId":"run","startedAt":"2026-11-28T15:00:00Z",
                     "startMs":0,"durationMs":16,"selfMs":16,"sqlCount":3,"sqlTotalMs":2.5,"sqlMaxMs":1,
                     "ownSqlCount":3,"ownSqlTotalMs":2.5,"ownSqlMaxMs":1,"complete":false,
                     "droppedFrames":1,"limitations":["PAYLOAD_LIMIT"],"children":[],
                     "sqlCapture":{"capturedExecutions":1,"capturedIntervals":1,"capturedTexts":1,
                        "droppedExecutions":2,"truncatedTexts":0,"payloadTruncated":true,"maxPayloadBytes":4096},
                     "sql":[{"executionId":"sql-1","startMs":4.125,"endMs":5.125,"ms":1,"text":"select 'Пример'"}]}
                    """;
            insert(jdbc, 1, "TRACE", now.minus(71, ChronoUnit.HOURS), payload);
            insert(jdbc, 2, "ACTION", now.minus(73, ChronoUnit.HOURS), payload);
            insert(jdbc, 3, "TRACE", now.minus(100, ChronoUnit.DAYS), payload);
            insert(jdbc, 4, "ACTION", now.minus(100, ChronoUnit.DAYS), payload);
            insert(jdbc, 5, "SECURITY", now.minus(100, ChronoUnit.DAYS), payload);
            insert(jdbc, 6, "TRACE", now, "{\"name\":\"old\",\"durationMs\":8,\"sqlCount\":2}");
            insert(jdbc, 7, "TRACE", now, "{invalid");
            jdbc.batchUpdate("INSERT INTO operation_log VALUES (?, 'TRACE', ?, ?)", IntStream.range(100, 601)
                    .mapToObj(id -> new Object[]{id, Timestamp.from(now.minus(73, ChronoUnit.HOURS)), payload}).toList());

            new RetentionPurgeJob(jdbc, traceDirectory.toString(), 90, 365, 365, 1, 15).purge();
            var purge = new RetentionPurgeJob(jdbc, 90, 365, 365, 15, 72);
            assertThat(Files.readString(oldFile)).isEqualTo("existing trace");
            assertThat(jdbc.queryForList("SELECT id FROM trace_settings", Long.class)).containsExactly(2L);
            assertThat(jdbc.queryForList("SELECT id FROM perf_stats", Long.class)).containsExactly(2L);
            assertThat(jdbc.queryForList("SELECT id FROM entity_change_log", Long.class)).containsExactly(2L);
            assertThat(exists(jdbc, 3)).isTrue();
            assertThat(exists(jdbc, 4)).isFalse();
            assertThat(exists(jdbc, 5)).isTrue();
            purge.purgeTraces();
            assertThat(purge.traceStatus().retentionHours()).isEqualTo(72);
            assertThat(purge.traceStatus().lastSuccessAt()).isAfterOrEqualTo(now);
            assertThat(purge.traceStatus().deletedInLastRun()).isEqualTo(502);
            assertThat(jdbc.queryForList("SELECT id FROM operation_log ORDER BY id", Long.class))
                    .containsExactly(1L, 2L, 5L, 6L, 7L);

            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken("reader", "", List.of()));
            SecurityContextHolder.setContext(context);
            var journal = new JournalQueryService(jdbc, purge);
            assertThatThrownBy(() -> journal.tracePayloadById(1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> journal.exportTrace(1, false)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> journal.exportTrace(1, true)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(journal::tracePurgeStatus).isInstanceOf(AccessDeniedException.class);
            context.setAuthentication(new UsernamePasswordAuthenticationToken("admin", "", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

            assertThat(journal.tracePayloadById(1)).isEqualTo(payload);
            assertThat(journal.exportTrace(1, true)).isEqualTo(payload);
            assertThat(journal.exportTrace(1, false)).contains("Read.list", "select 'Пример'", "complete=false",
                    "PAYLOAD_LIMIT", "JDBC measured=3  saved=1", "missingDetails=2", "interval=4.125..5.125 ms");
            assertThat(journal.exportTrace(2, true)).isNull();
            assertThat(journal.exportTrace(3, false)).isNull();
            assertThat(journal.exportTrace(6, false)).contains("LEGACY_TREE", "selfMs=unknown");
            assertThat(journal.exportTrace(7, false)).contains("INVALID_PAYLOAD");
            assertThatThrownBy(() -> journal.exportTrace(7, true)).isInstanceOf(IllegalArgumentException.class);

            new RetentionPurgeJob(jdbc, 90, 365, 0, 0, 0).purgeTraces();
            assertThat(exists(jdbc, 1)).isTrue();
            var shorter = new RetentionPurgeJob(jdbc, 90, 365, 0, 0, 70);
            shorter.purgeTraces();
            assertThat(exists(jdbc, 1)).isTrue();
            makeTraceDue(jdbc);
            shorter.purgeTraces();
            assertThat(shorter.traceStatus().deletedInLastRun()).isEqualTo(1);
            assertThat(journal.exportTrace(1, true)).isNull();

            var lastSuccess = purge.traceStatus().lastSuccessAt();
            jdbc.execute("DROP TABLE operation_log");
            makeTraceDue(jdbc);
            purge.purgeTraces();
            assertThat(journal.tracePurgeStatus().lastSuccessAt()).isEqualTo(lastSuccess);
            assertThat(journal.tracePurgeStatus().deletedInLastRun()).isZero();
            assertThat(journal.tracePurgeStatus().lastError()).isNotBlank();
            createLog(jdbc);
            makeTraceDue(jdbc);
            purge.purgeTraces();
            assertThat(journal.tracePurgeStatus().lastError()).isNull();
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private static void makeTraceDue(JdbcTemplate jdbc) {
        jdbc.update("UPDATE diag_job_lease SET next_run_at = CURRENT_TIMESTAMP WHERE job_name = 'trace-retention'");
    }

    private static void createLog(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TEMPORARY TABLE operation_log (id bigint PRIMARY KEY, event_type varchar(32),
                    started_at timestamp with time zone, payload text)
                """);
    }

    private static void insert(JdbcTemplate jdbc, long id, String type, Instant at, String payload) {
        jdbc.update("INSERT INTO operation_log VALUES (?, ?, ?, ?)", id, type, Timestamp.from(at), payload);
    }

    private static boolean exists(JdbcTemplate jdbc, long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM operation_log WHERE id = ?)", Boolean.class, id));
    }
}
