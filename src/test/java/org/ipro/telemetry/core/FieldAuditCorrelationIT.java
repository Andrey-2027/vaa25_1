package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.telemetry.model.EntityChangeLogEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.MDC;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;

class FieldAuditCorrelationIT {
    @Test void h2() throws Exception { verify("jdbc:h2:mem:correlation_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa",""); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresql() throws Exception { verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")); }

    private void verify(String url,String user,String password) throws Exception {
        var previousSecurity=SecurityContextHolder.getContext();
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password)) {
            var security=SecurityContextHolder.createEmptyContext();security.setAuthentication(new UsernamePasswordAuthenticationToken(
                    "admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));SecurityContextHolder.setContext(security);
            migration(f,url);
            f.clear();String trace=UUID.randomUUID().toString();MDC.put(MdcKeys.TRACE_ID,trace);
            var captured=new java.util.ArrayList<FieldAuditCorrelation>();
            f.tx.executeWithoutResult(status->{
                for(int i=0;i<2;i++)try(var scope=f.operations.beginOperation("same-trace:"+i)){
                    captured.add(FieldAuditCorrelation.of(f.operations.currentOperation()));f.mutate("INSERT",null);f.em.flush();
                }
                assertThat(f.count()).isZero();
            });
            var rows=new FieldAuditQueryService(f.jdbc).fetch(FieldHistory.Filter.all(),PageRequest.of(0,10));
            assertThat(rows).hasSize(2);assertThat(rows).extracting(FieldHistory.Row::operationId)
                    .containsExactlyInAnyOrderElementsOf(captured.stream().map(FieldAuditCorrelation::operationId).toList());
            for(var row:rows){var identity=captured.stream().filter(c->c.operationId().equals(row.operationId())).findFirst().orElseThrow();
                assertIdentity(row,identity);assertThat(row.traceId()).isEqualTo(trace);
                var reader=new FieldAuditQueryService(f.jdbc);assertIdentity(reader.details(row.id()).orElseThrow().row(),identity);
                assertIdentity(reader.search(FieldHistory.Filter.all(),PageRequest.of(0,10)).getContent().stream().filter(r->r.id()==row.id()).findFirst().orElseThrow(),identity);
                assertThat(reader.queryChanges(new FieldAuditQueryService.ChangeFilter(null,null,null,null,null,10)).stream()
                        .filter(r->r.id()==row.id()).findFirst().orElseThrow().operationId()).isEqualTo(identity.operationId());
            }
            // Same thread, new transaction, no operation: no identity inherited from the previous transaction.
            f.clear();
            MDC.put(MdcKeys.OPERATION_ID,"unconfirmed-mdc-operation");MDC.put(MdcKeys.INSTANCE_ID,"unconfirmed-instance");MDC.put(MdcKeys.RUN_ID,"unconfirmed-run");
            f.tx.executeWithoutResult(s->f.mutate("INSERT",null));assertNoIdentity(f);
            MDC.remove(MdcKeys.OPERATION_ID);MDC.remove(MdcKeys.INSTANCE_ID);MDC.remove(MdcKeys.RUN_ID);
            // Operation closes before Hibernate flushes the UPDATE at commit.
            f.clear();Long id=f.seed();FieldAuditCorrelation[] deferred={null};
            f.tx.executeWithoutResult(s->{try(var scope=f.operations.beginOperation("deferred")){
                deferred[0]=FieldAuditCorrelation.of(f.operations.currentOperation());f.mutate("UPDATE",id);
            }});
            assertIdentity(new FieldAuditQueryService(f.jdbc).fetch(FieldHistory.Filter.all(),PageRequest.of(0,10)).getFirst(),deferred[0]);
            // Several possible owners of a deferred flush: do not guess the last operation.
            f.clear();Long shared=f.seed();
            f.tx.executeWithoutResult(s->{for(int i=0;i<2;i++)try(var scope=f.operations.beginOperation("ambiguous:"+i)){f.mutate("UPDATE",shared);}});
            assertNoIdentity(f);
            // A suspended outer transaction must not lend its captured identity to REQUIRES_NEW.
            f.clear();var inner=new TransactionTemplate(f.manager);inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            f.tx.executeWithoutResult(s->{try(var scope=f.operations.beginOperation("outer")){ /* bind outer only */ }
                inner.executeWithoutResult(n->f.mutate("INSERT",null));s.setRollbackOnly();});assertNoIdentity(f);
            // Native Hibernate transaction with a live operation captures the same immutable identity.
            f.clear();try(var session=f.factory.openSession();var scope=f.operations.beginOperation("native")){
                var identity=FieldAuditCorrelation.of(f.operations.currentOperation());var tx=session.beginTransaction();
                var value=new org.ipro.settings.SettingValue(UUID.randomUUID().toString(),"GLOBAL",0);value.setStringValue("native");session.persist(value);tx.commit();
                assertIdentity(new FieldAuditQueryService(f.jdbc).fetch(FieldHistory.Filter.all(),PageRequest.of(0,10)).getFirst(),identity);
            }
        } finally {SecurityContextHolder.setContext(previousSecurity);}
    }

    private void migration(FieldAuditTransactionsIT.Fixture f,String url) throws Exception {
        // Simulate an existing table with a legacy producer and no identity columns.
        for(String column:List.of("operation_id","instance_id","run_id"))f.jdbc.execute("ALTER TABLE entity_change_log DROP COLUMN "+column);
        String payload=url.startsWith("jdbc:h2:")?"'[]' FORMAT JSON":"CAST('[]' AS jsonb)";
        f.jdbc.update("INSERT INTO entity_change_log(changed_at,change_type,entity,entity_id,trace_id,payload) VALUES(CURRENT_TIMESTAMP,'UPDATE','Legacy','1','legacy-trace',"+payload+")");
        String script="scripts/telemetry-history-operation-"+(url.startsWith("jdbc:h2:")?"h2":"postgresql")+".sql";
        try(var c=f.source.getConnection()){for(int i=0;i<2;i++)ScriptUtils.executeSqlScript(c,new FileSystemResource(script));}
        f.factory.getSchemaManager().validateMappedObjects();
        var row=new FieldAuditQueryService(f.jdbc).fetch(FieldHistory.Filter.all(),PageRequest.of(0,10)).getFirst();
        assertThat(row.traceId()).isEqualTo("legacy-trace");assertThat(row.operationId()).isNull();assertThat(row.instanceId()).isNull();assertThat(row.runId()).isNull();
        // All old public constructors remain callable and keep unknown identities unknown.
        var old=new FieldChangeRecord(java.time.Instant.now(),"UPDATE","Legacy","2",null, "legacy-trace",0,"[]");
        f.sink.acceptFieldChangeDurable(old);assertThat(old.operationId()).isNull();
        assertThat(f.sink.getState().failedBatches()).isZero();
    }
    private static void assertNoIdentity(FieldAuditTransactionsIT.Fixture f){
        assertThat(f.count()).isEqualTo(1);var row=f.jdbc.queryForMap("SELECT operation_id,instance_id,run_id FROM entity_change_log");
        assertThat(row.values()).containsOnlyNulls();
    }
    private static void assertIdentity(FieldHistory.Row row,FieldAuditCorrelation identity){
        assertThat(row.operationId()).isEqualTo(identity.operationId());assertThat(row.instanceId()).isEqualTo(identity.instanceId());assertThat(row.runId()).isEqualTo(identity.runId());
    }
}
