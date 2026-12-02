package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import jakarta.persistence.*;
import org.hibernate.Hibernate;
import org.hibernate.event.spi.*;
import org.hibernate.persister.entity.EntityPersister;
import org.ip.model.NomAttributeValue;
import org.ip.model.Nomenclature;
import org.ip.model.PrdSpecMtr;
import org.ip.model.PrdSpecOper;
import org.ip.model.ReceivingDocumentItem;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.FieldAudit;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.telemetry.config.TelemetryProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.fasterxml.jackson.databind.ObjectMapper;

class FieldAuditSectionsIT {
    @Test void h2RowsFollowParent() throws Exception {
        verify("jdbc:h2:mem:sections_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlRowsFollowParent() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password,Root.class,Row.class,MarkedRow.class,MarkedRoot.class,InheritedRow.class)) {
            FieldAuditBridge.configure(Set.of(),Set.of());
            Long root=f.tx.execute(s->{var r=new Root();r.name="parent";f.em.persist(r);return r.id;});
            for(String action:new String[]{"INSERT","UPDATE","DELETE"})for(boolean rollback:new boolean[]{false,true}) {
                FieldAuditBridge.configure(Set.of(),Set.of());
                Long row=action.equals("INSERT")?null:f.tx.execute(s->{var r=new Row();r.parent=f.em.getReference(Root.class,root);r.value="before";f.em.persist(r);return r.id;});
                f.jdbc.update("DELETE FROM entity_change_log");
                FieldAuditBridge.configure(Set.of("Root"),Set.of());
                f.tx.executeWithoutResult(s->{
                    Root parent=f.em.getReference(Root.class,root);
                    Row r=action.equals("INSERT")?new Row():f.em.find(Row.class,row);
                    r.parent=parent;
                    long sql=f.factory.getStatistics().getPrepareStatementCount();
                    if(action.equals("DELETE"))f.em.remove(r);
                    else {r.value="after";if(action.equals("INSERT"))f.em.persist(r);}
                    f.em.flush();
                    assertThat(f.factory.getStatistics().getPrepareStatementCount()-sql).as(action+" only; no parent SELECT").isEqualTo(1);
                    assertThat(Hibernate.isInitialized(parent)).isFalse();
                    assertThat(f.count()).as("not published before commit").isZero();
                    if(rollback)s.setRollbackOnly();
                });
                assertThat(f.count()).as(action+" rollback="+rollback).isEqualTo(rollback?0:1);
                if(!rollback){
                    var stored=f.jdbc.queryForMap("SELECT * FROM entity_change_log");
                    assertThat(stored.get("entity")).isEqualTo("Root");assertThat(stored.get("entity_id")).isEqualTo(root.toString());
                    assertThat(stored.get("change_type")).isEqualTo("UPDATE");
                    var summary=new ObjectMapper().readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).get(0);
                    assertThat(summary.path("field").asText()).isEqualTo("Row");
                    String counter=action.equals("INSERT")?"added":action.equals("DELETE")?"removed":"changed";
                    assertThat(summary.path(counter).asInt()).isEqualTo(1);
                    var detail=summary.path("rows").get(0);
                    assertThat(detail.path("id").asText()).isNotBlank();
                    assertThat(detail.path("lineNumber").isNull()).isTrue();
                    assertThat(detail.path("name").isNull()).isTrue();
                }
            }
            // Old configuration/row annotation cannot override a disabled parent, even for an orphan row.
            for(Set<String> configured:java.util.List.of(Set.<String>of(),Set.of("Row","MarkedRow"))) {
                f.jdbc.update("DELETE FROM entity_change_log");FieldAuditBridge.configure(configured,Set.of());
                f.tx.executeWithoutResult(s->{
                    var row=new Row();row.parent=f.em.getReference(Root.class,root);row.value="ignored";f.em.persist(row);
                    var marked=new MarkedRow();marked.parent=row.parent;marked.value="ignored";f.em.persist(marked);
                    var orphan=new MarkedRow();orphan.value="orphan";f.em.persist(orphan);
                });
                assertThat(f.count()).isZero();
            }
            // Parent annotation is sufficient; neither row annotation nor whitelist is needed.
            FieldAuditBridge.configure(Set.of(),Set.of());f.jdbc.update("DELETE FROM entity_change_log");
            f.tx.executeWithoutResult(s->{var parent=new MarkedRoot();parent.name="annotated";f.em.persist(parent);});
            Long marked=f.jdbc.queryForObject("SELECT id FROM audit_section_marked_root",Long.class);
            f.jdbc.update("DELETE FROM entity_change_log");
            f.tx.executeWithoutResult(s->{var row=new InheritedRow();row.parent=f.em.getReference(MarkedRoot.class,marked);row.value="inherited";f.em.persist(row);});
            assertThat(f.jdbc.queryForObject("SELECT entity FROM entity_change_log",String.class)).isEqualTo("MarkedRoot");

            // Parent and row changed in the same transaction share one audit record.
            f.jdbc.update("DELETE FROM entity_change_log");FieldAuditBridge.configure(Set.of("Root"),Set.of());
            f.tx.executeWithoutResult(s->{var parent=f.em.find(Root.class,root);parent.name="renamed";
                var row=new Row();row.parent=parent;row.value="one";f.em.persist(row);
                var other=new Row();other.parent=parent;other.value="two";f.em.persist(other);
            });
            assertThat(f.count()).isEqualTo(1);
            assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log",String.class)).isEqualTo("renamed");
            var changes=new ObjectMapper().readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class));
            assertThat(changes).hasSize(2);
            assertThat(java.util.stream.StreamSupport.stream(changes.spliterator(),false).map(item->item.path("field").asText()).toList())
                    .containsExactlyInAnyOrder("name","Row");
            for(var change:changes)if(change.path("field").asText().equals("Row"))assertThat(change.path("added").asInt()).isEqualTo(2);
            assertThat(f.sink.getState().failedBatches()).isZero();
        }
    }

    @Test void realNomenclatureAttributeEventsUseOnlyParentPolicy() {
        var previousSink=TelemetryBridge.getSink();var previousContext=SqlTimingBridge.operationContext();
        @SuppressWarnings("unchecked") Set<String> entities=(Set<String>)org.springframework.test.util.ReflectionTestUtils.getField(FieldAuditBridge.class,"entities");
        @SuppressWarnings("unchecked") Set<String> masks=(Set<String>)org.springframework.test.util.ReflectionTestUtils.getField(FieldAuditBridge.class,"redactFields");
        EventSink sink=mock(EventSink.class);EventSource session=mock(EventSource.class,RETURNS_DEEP_STUBS);
        EntityPersister persister=mock(EntityPersister.class);
        var parent=new Nomenclature();parent.setId(71L);var row=new NomAttributeValue();row.setId(91L);row.setNomenclature(parent);
        when(persister.getPropertyNames()).thenReturn(new String[]{"nomenclature"});
        when(session.getFactory().getMappingMetamodel().getEntityDescriptor(Nomenclature.class).getIdentifier(parent,session)).thenReturn(71L);
        try {
            TelemetryBridge.setSink(sink);SqlTimingBridge.setOperationContext(null);
            FieldAuditBridge.configure(Set.of("Nomenclature"),Set.of());
            var listener=new FieldAuditListener();Object[] state={parent};
            listener.onPostInsert(new PostInsertEvent(row,91L,state,persister,session));
            listener.onPreUpdate(new PreUpdateEvent(row,91L,state,state,persister,session));
            listener.onPreDelete(new PreDeleteEvent(row,91L,state,persister,session));
            var records=org.mockito.ArgumentCaptor.forClass(FieldChangeRecord.class);
            org.mockito.Mockito.verify(sink,times(3)).acceptFieldChangeDurable(records.capture());
            assertThat(records.getAllValues()).allSatisfy(record->{assertThat(record.entity()).isEqualTo("Nomenclature");assertThat(record.entityId()).isEqualTo("71");assertThat(record.payload()).contains("NomAttributeValue");});
            clearInvocations(sink);FieldAuditBridge.configure(Set.of("NomAttributeValue"),Set.of());
            listener.onPostInsert(new PostInsertEvent(row,91L,state,persister,session));
            verifyNoInteractions(sink);
            org.mockito.Mockito.verify(session,never()).createQuery(anyString());
        } finally {
            FieldAuditBridge.configure(entities,masks);SqlTimingBridge.setOperationContext(previousContext);
            if(previousSink==null)TelemetryBridge.clearSink(sink);else TelemetryBridge.setSink(previousSink);
        }
    }

    @Test void shippedConfigurationsListParentsRatherThanRows() throws Exception {
        Properties application=new Properties();
        // Test resources contain a separate application.properties; inspect the shipped main configuration.
        try(var input=Files.newBufferedReader(Path.of("src/main/resources/application.properties"))){application.load(input);}
        for(String configured:new String[]{application.getProperty("ipro.telemetry.field-audit.entities"),new TelemetryProperties().getFieldAudit().getEntities()}) {
            Set<String> names=Set.of(configured.split(","));
            for(Class<?> row:new Class<?>[]{ReceivingDocumentItem.class,PrdSpecMtr.class,PrdSpecOper.class,NomAttributeValue.class}) {
                assertThat(names).doesNotContain(row.getSimpleName());
                assertThat(names).contains(row.getAnnotation(TableSectionMetadata.class).parentEntity().getSimpleName());
            }
        }
    }

    @Entity(name="AuditSectionRoot") @Table(name="audit_section_root")
    public static class Root {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;String name;}
    @Entity(name="AuditSectionRow") @Table(name="audit_section_row")
    @TableSectionMetadata(parentEntity=Root.class,parentField="parent")
    public static class Row {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;@ManyToOne(fetch=FetchType.LAZY) Root parent;@Column(name="row_value") String value;}
    @Entity(name="AuditSectionMarkedRow") @Table(name="audit_section_marked_row") @FieldAudit
    @TableSectionMetadata(parentEntity=Root.class,parentField="parent")
    public static class MarkedRow {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;@ManyToOne(fetch=FetchType.LAZY) Root parent;@Column(name="row_value") String value;}
    @Entity(name="AuditSectionMarkedRoot") @Table(name="audit_section_marked_root") @FieldAudit
    public static class MarkedRoot {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;String name;}
    @Entity(name="AuditSectionInheritedRow") @Table(name="audit_section_inherited_row")
    @TableSectionMetadata(parentEntity=MarkedRoot.class,parentField="parent")
    public static class InheritedRow {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;@ManyToOne(fetch=FetchType.LAZY) MarkedRoot parent;@Column(name="row_value") String value;}
}
