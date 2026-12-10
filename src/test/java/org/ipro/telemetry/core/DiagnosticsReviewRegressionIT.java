package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.ipro.settings.SettingValue;
import org.ipro.telemetry.api.*;
import org.ipro.telemetry.model.OperationLogEntity;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import com.fasterxml.jackson.databind.ObjectMapper;

class DiagnosticsReviewRegressionIT {
    private static com.fasterxml.jackson.databind.JsonNode changeOf(com.fasterxml.jackson.databind.JsonNode payload,String field){
        for(var node:payload)if(field.equals(node.path("field").asText()))return node;
        throw new AssertionError("В payload нет изменения поля "+field+": "+payload);
    }

    private FieldAuditTransactionsIT.Fixture fixture(Class<?>... types) {
        return new FieldAuditTransactionsIT.Fixture(
                System.getenv().getOrDefault("DIAGNOSTICS_TEST_DATABASE_URL",
                        "jdbc:h2:mem:review_fix_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"),
                System.getenv().getOrDefault("DIAGNOSTICS_TEST_DATABASE_USER","sa"),
                System.getenv().getOrDefault("DIAGNOSTICS_TEST_DATABASE_PASSWORD",""),types);
    }

    @Test void realProducersKeepOriginAfterOperationScopeCloses() {
        try(var f=fixture(OperationLogEntity.class)) {
            var previous=SecurityContextHolder.getContext();
            var auth=SecurityContextHolder.createEmptyContext();
            auth.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("admin",null,
                    List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(auth);
            try {
                var journal=new OperationJournalService(f.jdbc);
                for(boolean denied:new boolean[]{false,true}) {
                    f.jdbc.update("DELETE FROM operation_log");
                    // Same ID in another JVM must remain a separate operation.
                    String operationId=null;
                    for(String run:List.of("run-A","run-B")) {
                        var context=new OperationContext(new PerfCounterStore(60),()->"alice",
                                new SlowOperationHandler(500,500,10,f.sink),64,
                                new OperationDetails.Origin("instance-A",run,"build-A"));
                        Throwable failure=denied?new org.springframework.security.access.AccessDeniedException("denied"):
                                new IllegalStateException("unexpected");
                        try(var request=ErrorOccurrences.openRequest("request")) {
                            var op=(Operation)context.beginFrame("save:Document");op.setEventType(EventType.ACTION);
                            context.endFrame(op,op.elapsedNanos(),failure);
                            new org.ipro.vaadin.telemetry.TelemetryErrorHandler().error(new com.vaadin.flow.server.ErrorEvent(failure));
                            if(operationId==null)operationId=op.getOperationId();
                            else f.jdbc.update("UPDATE operation_log SET operation_id=? WHERE operation_id=?",operationId,op.getOperationId());
                        }
                        f.sink.flush();
                        // Queued ACTION is persisted before rewriting the second JVM's ID.
                        if(run.equals("run-B")) f.jdbc.update("UPDATE operation_log SET operation_id=?",operationId);
                    }
                    var page=journal.search(new OperationJournal.Filter(null,null,OperationJournal.Mode.ALL,
                            null,null,null,null,null,null,null,false,null,null),PageRequest.of(0,50));
                    assertThat(page.getTotalElements()).isEqualTo(2);
                    assertThat(page.getContent()).allSatisfy(row->{
                        assertThat(row.eventCount()).isEqualTo(2);
                        assertThat(row.outcome()).isEqualTo(denied?OperationJournal.Outcome.DENIED:OperationJournal.Outcome.ERROR);
                        assertThat(journal.details(row.key(),PageRequest.of(0,50)).orElseThrow().events()).hasSize(2);
                    });
                    assertThat(f.jdbc.queryForList("SELECT instance_id FROM operation_log",String.class)).containsOnly("instance-A");
                }
            } finally {SecurityContextHolder.setContext(previous);}
        }
    }

    @Test void mixedFlushFoldsButIndependentOperationsDoNot() throws Exception {
        try(var f=fixture()) {
            Long id=f.seed();
            f.tx.executeWithoutResult(status->{
                try(var scope=f.operations.beginOperation("one-save")) {
                    var item=f.em.find(SettingValue.class,id);item.setStringValue("middle");f.em.flush();item.setStringValue("after");
                }
            });
            assertThat(f.count()).isEqualTo(1);
            var payload=new ObjectMapper().readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class));
            var stringValue=changeOf(payload,"stringValue");
            assertThat(stringValue.path("old").asText())
                .as("служебные поля вроде modifiedAt могут идти в payload раньше бизнес-поля").isEqualTo("before");
            assertThat(stringValue.path("new").asText()).isEqualTo("after");
            f.jdbc.update("DELETE FROM entity_change_log");
            f.tx.executeWithoutResult(status->{
                for(String value:List.of("independent-1","independent-2"))
                    try(var scope=f.operations.beginOperation(value)) {
                        f.em.find(SettingValue.class,id).setStringValue(value);f.em.flush();
                    }
            });
            assertThat(f.count()).isEqualTo(2);
            // Shared request trace must not merge a fully late second operation with the first.
            f.jdbc.update("DELETE FROM entity_change_log");
            org.slf4j.MDC.put(MdcKeys.TRACE_ID,"shared-request");
            try {
                f.tx.executeWithoutResult(status->{
                    try(var scope=f.operations.beginOperation("first")) {
                        f.em.find(SettingValue.class,id).setStringValue("first");f.em.flush();
                    }
                    try(var scope=f.operations.beginOperation("second")) {
                        f.em.find(SettingValue.class,id).setStringValue("second");
                    }
                });
                assertThat(f.count()).isEqualTo(2);
            } finally {org.slf4j.MDC.remove(MdcKeys.TRACE_ID);}
        }
    }

    @Test void reparentRecordsBothOwnersAndLargeSaveKeepsLimits() throws Exception {
        try(var f=fixture(FieldAuditSectionsIT.Root.class,FieldAuditSectionsIT.Row.class)) {
            FieldAuditBridge.configure(Set.of(),Set.of());
            Long[] ids=f.tx.execute(status->{
                var a=new FieldAuditSectionsIT.Root();a.name="A";f.em.persist(a);
                var b=new FieldAuditSectionsIT.Root();b.name="B";f.em.persist(b);
                var row=new FieldAuditSectionsIT.Row();row.parent=a;row.value="before";f.em.persist(row);
                return new Long[]{a.id,b.id,row.id};
            });
            FieldAuditBridge.configure(Set.of("Root"),Set.of());
            f.tx.executeWithoutResult(status->{var row=f.em.find(FieldAuditSectionsIT.Row.class,ids[2]);
                row.parent=f.em.getReference(FieldAuditSectionsIT.Root.class,ids[1]);row.value="after";});
            assertThat(f.count()).isEqualTo(2);
            for(int i=0;i<2;i++) {
                var payload=new ObjectMapper().readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity_id=?",String.class,ids[i].toString())).get(0);
                assertThat(payload.path(i==0?"removed":"added").asInt()).isEqualTo(1);
                assertThat(payload.path("rows").get(0).path("action").asText()).isEqualTo(i==0?"DELETE":"INSERT");
            }
            f.jdbc.update("DELETE FROM entity_change_log");
            long start=System.nanoTime();
            f.tx.executeWithoutResult(status->{
                var parent=f.em.getReference(FieldAuditSectionsIT.Root.class,ids[1]);
                for(int i=0;i<1000;i++){var row=new FieldAuditSectionsIT.Row();row.parent=parent;row.value="value-"+i;f.em.persist(row);}
            });
            System.out.printf("REVIEW_LARGE_SAVE rows=1000 elapsedMs=%.1f%n",(System.nanoTime()-start)/1e6);
            assertThat(f.count()).isEqualTo(1);
            String json=f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class);
            var section=new ObjectMapper().readTree(json).get(0);
            assertThat(section.path("added").asInt()).isEqualTo(1000);
            assertThat(section.path("storedRows").asInt()).isLessThanOrEqualTo(200);
            assertThat(section.path("omittedRows").asInt()).isGreaterThanOrEqualTo(800);
            assertThat(json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(256*1024);
        }
    }
}
