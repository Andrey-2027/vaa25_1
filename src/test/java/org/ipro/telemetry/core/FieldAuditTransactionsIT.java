package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.SessionFactory;
import org.ipro.settings.SettingValue;
import org.ipro.telemetry.model.EntityChangeLogEntity;
import org.ipro.telemetry.model.OperationLogEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.assertj.core.api.SoftAssertions;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

/** Same JpaTransactionManager/flush boundaries as application writes, on real mapped SettingValue. */
class FieldAuditTransactionsIT {
    @Test void h2CommitAndRollback() {
        verify("jdbc:h2:mem:audit_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlCommitAndRollback() {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) {
        try(var f=new Fixture(url,user,password)) {
            SoftAssertions softly=new SoftAssertions();
            for(boolean operation:ListSupport.BOOLEANS)for(String type:new String[]{"INSERT","UPDATE","DELETE"})for(boolean rollback:ListSupport.BOOLEANS) {
                f.clear();Long existing=type.equals("INSERT")?null:f.seed();
                f.jdbc.update("DELETE FROM entity_change_log");
                long[] before={-1};
                f.tx.executeWithoutResult(status->{
                    if(operation){try(var scope=f.operations.beginOperation("audit:"+type)){f.mutate(type,existing);f.em.flush();}}
                    else {f.mutate(type,existing);f.em.flush();}
                    before[0]=f.count();if(rollback)status.setRollbackOnly();
                });
                long after=f.count();String label=(url.startsWith("jdbc:h2")?"H2":"PostgreSQL")+" "+type+" operation="+operation+" rollback="+rollback;
                System.out.println("AUDIT_BOUNDARY "+label+" beforeCommit="+before[0]+" afterCompletion="+after);
                softly.assertThat(before[0]).as(label+" must not publish before commit").isZero();
                softly.assertThat(after).as(label+" committed changes only").isEqualTo(rollback?0:1);
                if(!rollback)softly.assertThat(f.jdbc.queryForObject("SELECT operation_id FROM entity_change_log",String.class))
                        .as(label+" confirmed operation only").matches(value->operation?value!=null:value==null);
                long business=f.jdbc.queryForObject("SELECT count(*) FROM setting_value",Long.class);
                softly.assertThat(business).as(label+" business outcome").isEqualTo(type.equals("INSERT")?(rollback?0:1):type.equals("DELETE")?(rollback?1:0):1);
            }
            softly.assertAll();
            completionBoundaries(f);
            nativeTransactions(f);
            separateInnerTransaction(f);
            auditFailureDoesNotUndoBusinessCommit(f);
            immutableCapture(f);
            remainingOperationSnapshots(f);
        }
    }
    private static final class ListSupport {static final boolean[] BOOLEANS={false,true};}

    private void completionBoundaries(Fixture f) {
        f.clear();Long id=f.seed();
        f.tx.executeWithoutResult(status->{
            try(var operation=f.operations.beginOperation("audit:commit-flush")){
                f.em.find(SettingValue.class,id).setStringValue("commit-time-flush");
            }
            assertThat(f.count()).isZero(); // Hibernate will flush after this callback returns.
        });
        assertThat(f.count()).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).contains("commit-time-flush");

        f.clear();
        try(var operation=f.operations.beginOperation("audit:operation-outside-rollback")){
            f.tx.executeWithoutResult(status->{f.mutate("INSERT",null);f.em.flush();status.setRollbackOnly();});
        }
        assertThat(f.count()).isZero();

        f.clear();
        try(var operation=f.operations.beginOperation("audit:two-transactions")){
            f.tx.executeWithoutResult(status->{f.mutate("INSERT",null);f.em.flush();});
            f.tx.executeWithoutResult(status->{f.mutate("INSERT",null);f.em.flush();status.setRollbackOnly();});
        }
        assertThat(f.count()).isEqualTo(1);

        f.clear();
        f.tx.executeWithoutResult(status->{try(var operation=f.operations.beginOperation("audit:caught-operation-failure")){
            f.mutate("INSERT",null);f.em.flush();operation.fail(new IllegalStateException("caught by caller; business transaction commits"));
        }});
        assertThat(f.count()).isEqualTo(1); // The database outcome is authoritative.
    }

    private void nativeTransactions(Fixture f) {
        for(boolean rollback:ListSupport.BOOLEANS){
            f.clear();
            try(var session=f.factory.openSession()){
                var transaction=session.beginTransaction();
                var value=new SettingValue(UUID.randomUUID().toString(),"GLOBAL",0);value.setStringValue("native");
                session.persist(value);session.flush();assertThat(f.count()).isZero();
                if(rollback)transaction.rollback();else transaction.commit();
            }
            assertThat(f.count()).isEqualTo(rollback?0:1);
        }
    }

    private void separateInnerTransaction(Fixture f) {
        f.clear();
        var inner=new TransactionTemplate(f.manager);
        inner.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        f.tx.executeWithoutResult(outer->{
            f.mutate("INSERT",null);f.em.flush();assertThat(f.count()).isZero();
            inner.executeWithoutResult(status->{f.mutate("INSERT",null);f.em.flush();});
            assertThat(f.count()).isEqualTo(1);outer.setRollbackOnly();
        });
        assertThat(f.count()).isEqualTo(1);
        assertThat(f.jdbc.queryForObject("SELECT count(*) FROM setting_value",Long.class)).isEqualTo(1);
    }

    private void auditFailureDoesNotUndoBusinessCommit(Fixture f) {
        f.clear();long failed=f.sink.getState().failedBatches();
        f.jdbc.execute("ALTER TABLE entity_change_log ADD CONSTRAINT audit_commit_probe CHECK (entity <> 'SettingValue')");
        try{
            f.tx.executeWithoutResult(status->{
                try(var operation=f.operations.beginOperation("audit:write-fails")){f.mutate("INSERT",null);f.em.flush();}
                assertThat(f.sink.getState().failedBatches()).isEqualTo(failed);assertThat(f.count()).isZero();
            });
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM setting_value",Long.class)).isEqualTo(1);
            assertThat(f.count()).isZero();assertThat(f.sink.getState().failedBatches()).isEqualTo(failed+1);
            assertThat(f.sink.getState().lastError()).containsIgnoringCase("audit_commit_probe");
            f.tx.executeWithoutResult(status->{f.mutate("INSERT",null);f.em.flush();status.setRollbackOnly();});
            assertThat(f.sink.getState().failedBatches()).isEqualTo(failed+1);
        }finally{f.jdbc.execute("ALTER TABLE entity_change_log DROP CONSTRAINT audit_commit_probe");}
    }

    private void immutableCapture(Fixture f) {
        f.clear();var previous=MDC.getCopyOfContextMap();
        try{
            MDC.put(MdcKeys.USER,"captured-user");MDC.put(MdcKeys.TRACE_ID,UUID.randomUUID().toString());
            f.tx.executeWithoutResult(status->{
                var value=new SettingValue(UUID.randomUUID().toString(),"GLOBAL",0);value.setStringValue("captured-value");
                f.em.persist(value);f.em.flush();f.em.detach(value);value.setStringValue("not-saved");
                MDC.put(MdcKeys.USER,"changed-after-capture");assertThat(f.count()).isZero();
            });
            assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).contains("captured-value").doesNotContain("not-saved");
            assertThat(f.jdbc.queryForObject("SELECT user_id FROM entity_change_log",String.class)).isEqualTo("captured-user");
        }finally{if(previous==null)MDC.clear();else MDC.setContextMap(previous);}
    }

    private void remainingOperationSnapshots(Fixture f) {
        for(boolean rollback:ListSupport.BOOLEANS){
            f.clear();FieldAuditBridge.configure(Set.of(),Set.of());
            try{
                f.tx.executeWithoutResult(status->{
                    try(var scope=f.operations.beginOperation("audit:operation-handler")){
                        var value=new SettingValue(UUID.randomUUID().toString(),"GLOBAL",0);value.setStringValue("handler-value");f.em.persist(value);
                        var accumulator=f.operations.currentOperation().fieldAudit("SettingValue",value.getId().toString());
                        accumulator.setType("INSERT");accumulator.addScalar(new FieldChange("stringValue",null,"handler-value"));
                    }
                    assertThat(f.count()).isZero();if(rollback)status.setRollbackOnly();
                });
                assertThat(f.count()).isEqualTo(rollback?0:1);
            }finally{FieldAuditBridge.configure(Set.of("SettingValue"),Set.of());}
        }
    }

    static final class Fixture implements AutoCloseable {
        final DriverManagerDataSource source;final JdbcTemplate jdbc;final String schema;
        final SessionFactory factory;final JpaTransactionManager manager;final TransactionTemplate tx;final EntityManager em;
        final AsyncEventSink sink;final OperationContext operations;
        private final org.ipro.telemetry.api.EventSink previousSink=TelemetryBridge.getSink();
        private final OperationContext previousContext=SqlTimingBridge.operationContext();
        private final Map<String,String> previousMdc=MDC.getCopyOfContextMap();
        @SuppressWarnings("unchecked") private final Set<String> oldEntities=(Set<String>)ReflectionTestUtils.getField(FieldAuditBridge.class,"entities");
        @SuppressWarnings("unchecked") private final Set<String> oldRedaction=(Set<String>)ReflectionTestUtils.getField(FieldAuditBridge.class,"redactFields");
        Fixture(String url,String user,String password,Class<?>... extraTypes) {
            this(false,url,user,password,extraTypes);
        }
        Fixture(boolean journal,String url,String user,String password,Class<?>... extraTypes) {
            source=new DriverManagerDataSource(url,user,password);jdbc=new JdbcTemplate(source);
            schema="audit_"+UUID.randomUUID().toString().replace("-","");jdbc.execute("CREATE SCHEMA "+schema);source.setSchema(schema);
            var bootstrap=new BootstrapServiceRegistryBuilder().applyIntegrator(new FieldAuditIntegrator()).build();
            var registry=new StandardServiceRegistryBuilder(bootstrap).applySettings(Map.of(
                    "hibernate.connection.datasource",source,"hibernate.default_schema",schema,
                    "hibernate.hbm2ddl.auto","create","hibernate.hbm2ddl.halt_on_error","true","hibernate.generate_statistics","true",
                    "hibernate.jpa.compliance.proxy","true")).build();
            var metadata=new MetadataSources(registry).addAnnotatedClass(SettingValue.class).addAnnotatedClass(EntityChangeLogEntity.class);
            if(journal)metadata.addAnnotatedClass(OperationLogEntity.class);
            for(Class<?> type:extraTypes)metadata.addAnnotatedClass(type);
            factory=metadata.buildMetadata().buildSessionFactory();
            manager=new JpaTransactionManager(factory);manager.setDataSource(source);tx=new TransactionTemplate(manager);em=SharedEntityManagerCreator.createSharedEntityManager(factory);
            sink=new AsyncEventSink(jdbc,new DataSourceTransactionManager(source),64);TelemetryBridge.setSink(sink);
            OperationCompletionHandler completion=journal
                    ?new CompositeOperationHandler(List.of(new SlowOperationHandler(1000,1000,5,sink),new FieldAuditOperationHandler(sink)))
                    :new FieldAuditOperationHandler(sink);
            operations=new OperationContext(new PerfCounterStore(60),()->"audit-user",completion,64);
            SqlTimingBridge.setOperationContext(operations);FieldAuditBridge.configure(Set.of("SettingValue"),Set.of());
        }
        void mutate(String type,Long id) {
            if(type.equals("INSERT")){var v=new SettingValue(UUID.randomUUID().toString(),"GLOBAL",0);v.setStringValue("before");em.persist(v);}
            else {var v=em.find(SettingValue.class,id);if(type.equals("DELETE"))em.remove(v);else v.setStringValue("after");}
        }
        Long seed(){FieldAuditBridge.configure(Set.of(),Set.of());try{return tx.execute(s->{var v=new SettingValue(UUID.randomUUID().toString(),"GLOBAL",0);v.setStringValue("before");em.persist(v);return v.getId();});}finally{FieldAuditBridge.configure(Set.of("SettingValue"),Set.of());}}
        void clear(){jdbc.update("DELETE FROM entity_change_log");jdbc.update("DELETE FROM setting_value");}
        long count(){return jdbc.queryForObject("SELECT count(*) FROM entity_change_log",Long.class);}
        @Override public void close(){try{sink.close();factory.close();jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}finally{
            FieldAuditBridge.configure(oldEntities,oldRedaction);SqlTimingBridge.setOperationContext(previousContext);
            if(previousSink==null)TelemetryBridge.clearSink(sink);else TelemetryBridge.setSink(previousSink);
            if(previousMdc==null)MDC.clear();else MDC.setContextMap(previousMdc);
        }}
    }
}
