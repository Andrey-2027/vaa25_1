package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
class TraceEvidencePlanIT {
    @Test void measureActualLookupWithLargeJournalAndCompetingIndexes() throws Exception {
        try (var db = AddressedTraceWindowsIT.fixture(true)) {
            db.jdbc.execute("""
                    INSERT INTO operation_log(event_type,level,started_at,n1,session_id,trace_window_id,operation,payload,duration_ms)
                    SELECT CASE WHEN n%25=0 THEN 'TRACE' WHEN n%10=0 THEN 'ERROR' WHEN n%3=0 THEN 'ACTION' ELSE 'PERF_METHOD' END,
                        'INFO', CURRENT_TIMESTAMP - (n%604800)*INTERVAL '1 second', false,
                        CAST(CAST(md5(CAST(n%2000 AS text)) AS uuid) AS text),
                        CASE WHEN n%25=0 AND n%4<>0 THEN CAST(md5(CAST(n%500 AS text)) AS uuid) END,
                        'Acceptance.list', '{"schemaVersion":2,"name":"Acceptance.list","text":"'||repeat(md5(CAST(n AS text)),48)||'"}', 1.0
                    FROM generate_series(1,500000) n
                    """);
            UUID window = UUID.randomUUID();
            TraceEvidenceIT.insert(db,"TRACE",db.first,window,Instant.now().minusSeconds(420000),"target","{\"name\":\"target\"}");
            db.jdbc.execute("VACUUM (ANALYZE) operation_log");
            var out = Path.of("target/dg2-17-5-4-20261212/measurements"); Files.createDirectories(out);
            String sql;
            try (var connection=db.source.getConnection()) {
                sql = OperationJournalService.traceLookupSql(db.clock.dialect(connection).traceEvidenceIdentity());
            }
            Files.writeString(out.resolve("query.sql"),sql);
            measure(db,sql,window,out,"before");
            db.jdbc.execute("CREATE INDEX ix_trace_candidate_full ON operation_log(session_id COLLATE \"C\",trace_window_id,started_at DESC,id DESC)");
            measure(db,sql,window,out,"full");
            db.jdbc.execute("DROP INDEX ix_trace_candidate_full");
            db.jdbc.execute("CREATE INDEX ix_operation_log_session_trace_window ON operation_log(session_id COLLATE \"C\",trace_window_id,started_at DESC,id DESC) WHERE event_type='TRACE'");
            measure(db,sql,window,out,"partial");
            assertThat(Files.readString(out.resolve("partial-miss.json"))).contains("ix_operation_log_session_trace_window");
            assertThat(new OperationJournalService(db.jdbc).findTrace(db.first,window)).isPresent();
        }
    }
    private void measure(AddressedTraceWindowsIT.Fixture db,String sql,UUID window,Path out,String stage) throws Exception {
        for (String kind:java.util.List.of("found","miss")) {
            String plan=db.jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) "+sql,String.class,
                    db.first.toString(),kind.equals("found")?window:UUID.randomUUID());
            Files.writeString(out.resolve(stage+"-"+kind+".json"),plan);
            System.out.println("TRACE_LOOKUP "+stage+" "+kind+" "+plan);
        }
        String sizes=db.jdbc.queryForList("""
                SELECT indexrelname,pg_relation_size(indexrelid) AS bytes FROM pg_stat_user_indexes
                WHERE schemaname=current_schema() AND indexrelname LIKE 'ix_%trace%' ORDER BY indexrelname
                """).toString();
        Files.writeString(out.resolve(stage+"-sizes.txt"),sizes);
    }
}
