package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.ipro.telemetry.api.TraceService.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;

class TraceEvidenceIT {
    @Test void h2ExactEvidence() throws Exception { verify(false); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlExactEvidence() throws Exception { verify(true); }
    private void verify(boolean postgres) throws Exception {
        try (var db = AddressedTraceWindowsIT.fixture(postgres)) {
            var ddl = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(
                    "scripts/telemetry-trace-evidence-" + (postgres ? "postgresql" : "h2") + ".sql"));
            ddl.populate(db.ddl); ddl.populate(db.ddl);
            var journal = new OperationJournalService(db.jdbc);
            UUID old = UUID.randomUUID(), current = UUID.randomUUID();
            Instant start = Instant.parse("2026-01-01T10:00:00Z");
            assertThat(journal.findTrace(db.first,current)).isEmpty();
            insert(db,"TRACE",db.first,old,start,"old","{\"name\":\"old\"}");
            insert(db,"TRACE",db.second,current,start,"other-login","{\"name\":\"other\"}");
            insert(db,"ACTION",db.first,current,start,"not-trace","{}");
            insert(db,"TRACE",db.first,null,start,"legacy","{}");
            long first = insert(db,"TRACE",db.first,current,start,"one","{\"name\":\"exact\"}");
            long latest = insert(db,"TRACE",db.first,current,start,"two","{\"name\":\"latest\"}");
            assertThat(journal.findTrace(db.first,current)).get().satisfies(row -> {
                assertThat(row.eventId()).isEqualTo(latest); assertThat(row.operation()).isEqualTo("two");
            });
            assertThat(journal.traceDetails(db.first,old,latest,PageRequest.of(0,20))).isEmpty();
            assertThat(journal.traceDetails(db.second,current,latest,PageRequest.of(0,20))).isEmpty();
            var exact = journal.traceDetails(db.first,current,first,PageRequest.of(0,20)).orElseThrow();
            assertThat(exact.payloadEventId()).isEqualTo(first); assertThat(exact.payload()).contains("exact");
            // Same operation key, a different window: the requested event has no payload.
            insert(db,"TRACE",db.first,old,start,"missing","{\"name\":\"wrong-window\"}");
            long missing = insert(db,"TRACE",db.first,current,start,"missing",null);
            assertThat(journal.traceDetails(db.first,current,missing,PageRequest.of(0,20))).get()
                    .satisfies(row -> { assertThat(row.payload()).isNull(); assertThat(row.payloadEventId()).isNull(); });
            db.jdbc.update("DELETE FROM operation_log WHERE id=?",latest);
            assertThat(journal.traceDetails(db.first,current,latest,PageRequest.of(0,20))).isEmpty();
            var requested = db.trace.startWindow(Scope.session(db.run, db.first, "alice"), 2);
            assertThat(db.trace.requestedWindows()).contains(requested);
            var previous = SecurityContextHolder.getContext();
            try {
                SecurityContextHolder.clearContext();
                assertThatThrownBy(() -> journal.findTrace(db.first,current)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> journal.traceDetails(db.first,current,first,PageRequest.of(0,20))).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(db.trace::requestedWindows).isInstanceOf(AccessDeniedException.class);
            } finally { SecurityContextHolder.setContext(previous); }
        }
    }
    static long insert(AddressedTraceWindowsIT.Fixture db, String type, UUID session, UUID window, Instant at, String operation, String payload) {
        db.jdbc.update("""
                INSERT INTO operation_log(event_type,level,started_at,n1,session_id,trace_window_id,operation_id,
                    instance_id,run_id,operation,payload,duration_ms) VALUES (?,'INFO',?,false,?,?,?,'test',?,?,?,1.0)
                """, type,OffsetDateTime.ofInstant(at,java.time.ZoneOffset.UTC),session.toString(),window,operation,
                db.run.toString(),operation,payload);
        return db.jdbc.queryForObject("SELECT MAX(id) FROM operation_log",Long.class);
    }
}
