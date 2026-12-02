package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import jakarta.persistence.*;
import org.hibernate.Hibernate;
import org.hibernate.event.spi.EventSource;
import org.hibernate.event.spi.PreUpdateEvent;
import org.hibernate.persister.entity.EntityPersister;
import org.ipro.telemetry.api.FieldAudit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class FieldAuditLimitsIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    @Test void h2KindsAndLimits() throws Exception {
        verify("jdbc:h2:mem:limits_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlKindsAndLimits() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password,Typed.class)) {
            FieldAuditBridge.configure(Set.of(),Set.of("secret"));
            Long id=f.tx.execute(s->{var item=new Typed();item.name="a".repeat(496)+"😀tail";item.empty="";item.secret="DO-NOT-LEAK";
                item.literal="***";item.ellipsis="literal...";item.number=new BigDecimal("1.25");item.active=true;
                item.day=LocalDate.of(2026,11,30);item.kind=Kind.A;item.uuid=UUID.randomUUID();item.tags.add("NOT-A-FIELD");
                f.em.persist(item);return item.id;});
            String insert=f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity='Typed'",String.class);
            var fields=JSON.readTree(insert);
            assertThat(field(fields,"empty").path("oldValue").path("kind").asText()).isEqualTo("ABSENT");
            assertThat(field(fields,"empty").path("newValue").path("kind").asText()).isEqualTo("EMPTY");
            assertThat(field(fields,"secret").path("newValue").path("kind").asText()).isEqualTo("MASKED");
            assertThat(field(fields,"secret").path("newValue").has("originalLength")).isFalse();
            assertThat(field(fields,"literal").path("newValue").path("kind").asText()).isEqualTo("SCALAR");
            assertThat(field(fields,"ellipsis").path("newValue").path("truncated").asBoolean()).isFalse();
            assertThat(field(fields,"name").path("newValue").path("truncated").asBoolean()).isTrue();
            assertThat(field(fields,"name").path("new").asText().length()).isLessThanOrEqualTo(200);
            assertThat(fields.get(0).path("capture").path("recordNameTruncated").asBoolean()).isTrue();
            for(var pair:Map.of("number","NUMBER","active","BOOLEAN","day","TEMPORAL","kind","ENUM","uuid","UUID").entrySet())
                assertThat(field(fields,pair.getKey()).path("newValue").path("type").asText()).isEqualTo(pair.getValue());
            assertThat(insert).doesNotContain("NOT-A-FIELD","DO-NOT-LEAK","PersistentBag");
            assertThat(names(fields)).doesNotContain("tags");

            f.jdbc.update("DELETE FROM entity_change_log");
            f.tx.executeWithoutResult(s->{var item=f.em.find(Typed.class,id);assertThat(Hibernate.isInitialized(item.tags)).isFalse();
                item.nullable="middle";item.literal="changed";f.em.flush();item.nullable="";item.literal="***";f.em.flush();
                assertThat(Hibernate.isInitialized(item.tags)).isFalse();});
            fields=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class));
            assertThat(field(fields,"nullable").path("oldValue").path("kind").asText()).isEqualTo("NULL");
            assertThat(field(fields,"nullable").path("newValue").path("kind").asText()).isEqualTo("EMPTY");
            assertThat(field(fields,"literal").path("newValue").path("kind").asText()).isEqualTo("SCALAR");

            // Mapping/runtime collection exclusion must not call equals, iterate or count the collection.
            Collection<String> trap=new AbstractCollection<>() {
                public Iterator<String> iterator(){throw new AssertionError("collection iterated");}
                public int size(){throw new AssertionError("collection counted");}
            };
            EntityPersister persister=mock(EntityPersister.class);when(persister.getPropertyNames()).thenReturn(new String[]{"tags"});
            new FieldAuditListener().onPreUpdate(new PreUpdateEvent(new Typed(),id,new Object[]{trap},new Object[]{List.of()},persister,mock(EventSource.class)));
            assertThat(f.count()).isEqualTo(1);

            var limited=new FieldAuditAccumulator("Typed",id.toString());limited.setType("UPDATE");
            for(int i=0;i<205;i++)limited.addSection(i<100?"A":"B","INSERT",row(i,1,false));
            limited.addSection("B","UPDATE",row(204,1,false));
            limited.addSection("B","DELETE",row(204,1,false)); // Omitted details still fold/cancel exactly.
            limited.addSection("A","DELETE",row(0,1,false));
            limited.addSection("B","INSERT",row(999,1,false)); // A released detailed slot can be reused.
            var record=limited.toRecord();assertThat(record.fieldCount()).isEqualTo(2);
            f.jdbc.update("DELETE FROM entity_change_log");f.sink.acceptFieldChangeDurable(record);
            var sections=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class));
            JsonNode capture=sections.get(0).path("capture");
            assertThat(capture.path("totalRows").asInt()).isEqualTo(204);assertThat(capture.path("storedRows").asInt()).isEqualTo(200);
            assertThat(capture.path("omittedRows").asInt()).isEqualTo(4);assertThat(capture.path("added").asInt()).isEqualTo(204);
            assertThat(capture.path("rowsTruncated").asBoolean()).isTrue();
            assertThat(capture.path("payloadTruncated").asBoolean()).isFalse();
            int stored=0,omitted=0;for(var section:sections){stored+=section.path("storedRows").asInt();omitted+=section.path("omittedRows").asInt();}
            assertThat(stored).isEqualTo(200);assertThat(omitted).isEqualTo(4);

            var large=new FieldAuditAccumulator("Typed",id.toString());large.setType("UPDATE");
            for(int i=0;i<205;i++)large.addSection("Wide","INSERT",row(i,40,true));
            var bounded=large.toRecord();assertThat(bounded.payload().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(FieldAuditAccumulator.MAX_PAYLOAD_BYTES);
            f.jdbc.update("DELETE FROM entity_change_log");f.sink.acceptFieldChangeDurable(bounded);
            sections=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class));capture=sections.get(0).path("capture");
            int kept=capture.path("storedRows").asInt();assertThat(kept).isBetween(1,199);
            assertThat(capture.path("totalRows").asInt()).isEqualTo(205);assertThat(capture.path("omittedRows").asInt()).isEqualTo(205-kept);
            assertThat(capture.path("payloadTruncated").asBoolean()).isTrue();assertThat(capture.path("added").asInt()).isEqualTo(205);
            assertThat(f.sink.getState().failedBatches()).isZero();
        }
    }
    @Test void unavailableValuesNeverInvokeBusinessFormatting() throws Exception {
        Object trap=new Object(){@Override public String toString(){throw new AssertionError("business formatter");}};
        var unavailable=FieldAuditLabels.value(trap,null,true,false,200);
        assertThat(unavailable.text()).isNull();assertThat(unavailable.metadata().get("kind")).isEqualTo("UNAVAILABLE");
        var unfetched=FieldAuditLabels.value(org.hibernate.bytecode.enhance.spi.LazyPropertyInitializer.UNFETCHED_PROPERTY,null,true,false,200);
        assertThat(unfetched.metadata().get("reason")).isEqualTo("UNFETCHED");
        assertThat(FieldAuditLabels.value(null,null,false,false,200).metadata().get("kind")).isEqualTo("ABSENT");
        assertThat(FieldAuditLabels.value(null,null,true,false,200).metadata().get("kind")).isEqualTo("NULL");
        var unicode=FieldAuditLabels.value("a".repeat(196)+"😀tail",null,true,false,200);
        assertThat(unicode.text()).isEqualTo("a".repeat(196)+"...");
        assertThat(unicode.metadata().get("truncated")).isEqualTo(true);
        // Missing UPDATE oldState is unknown, not an absent INSERT side or a known null.
        var previousSink=TelemetryBridge.getSink();var previousContext=SqlTimingBridge.operationContext();
        var sink=mock(org.ipro.telemetry.api.EventSink.class);var persister=mock(EntityPersister.class);
        when(persister.getPropertyNames()).thenReturn(new String[]{"nullable"});
        try {
            TelemetryBridge.setSink(sink);SqlTimingBridge.setOperationContext(null);
            new FieldAuditListener().onPreUpdate(new PreUpdateEvent(new Typed(),7L,new Object[]{null},null,persister,mock(EventSource.class)));
            var record=org.mockito.ArgumentCaptor.forClass(org.ipro.telemetry.api.FieldChangeRecord.class);
            org.mockito.Mockito.verify(sink).acceptFieldChangeDurable(record.capture());
            var field=JSON.readTree(record.getValue().payload()).get(0);
            assertThat(field.path("oldValue").path("kind").asText()).isEqualTo("UNAVAILABLE");
            assertThat(field.path("newValue").path("kind").asText()).isEqualTo("NULL");
        } finally {
            SqlTimingBridge.setOperationContext(previousContext);
            if(previousSink==null)TelemetryBridge.clearSink(sink);else TelemetryBridge.setSink(previousSink);
        }
    }
    @Test void scalarPayloadOmissionsAreExplicit() throws Exception {
        var accumulator=new FieldAuditAccumulator("Typed","1");accumulator.setType("UPDATE");
        for(int i=0;i<700;i++){
            var value=FieldAuditLabels.value("😀\\\"\n".repeat(100),null,true,false,200);
            accumulator.addScalar(new FieldChange("field"+i,null,value.text()),null,null,Map.of("kind","NULL"),value.metadata());
        }
        var record=accumulator.toRecord();var fields=JSON.readTree(record.payload());
        assertThat(record.payload().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(FieldAuditAccumulator.MAX_PAYLOAD_BYTES);
        assertThat(fields.size()).isEqualTo(record.fieldCount());assertThat(fields.get(0).path("capture").path("omittedFields").asInt()).isEqualTo(700-fields.size());
        assertThat(fields.get(0).path("capture").path("payloadTruncated").asBoolean()).isTrue();
    }
    private static Map<String,Object> row(int id,int columns,boolean wide) {
        Map<String,Object> row=new LinkedHashMap<>();row.put("id",String.valueOf(id));row.put("name","row");row.put("lineNumber",String.valueOf(id));
        List<Map<String,Object>> fields=new ArrayList<>();
        for(int i=0;i<columns;i++){
            var value=FieldAuditLabels.value(wide?"😀\\\"\n".repeat(100):"text",null,true,false,200);
            fields.add(FieldAuditAccumulator.fieldJson(new FieldChange("field"+i,null,value.text()),null,null,Map.of("kind","ABSENT","truncated",false),value.metadata()));
        }
        row.put("changes",fields);return row;
    }
    private static JsonNode field(JsonNode fields,String name){for(var field:fields)if(field.path("field").asText().equals(name))return field;throw new AssertionError(name);}
    private static List<String> names(JsonNode fields){List<String> names=new ArrayList<>();fields.forEach(field->names.add(field.path("field").asText()));return names;}
    enum Kind {A,B}
    @Entity(name="AuditTyped") @Table(name="audit_typed") @FieldAudit
    public static class Typed {
        @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
        @Column(length=2000) String name;
        String empty;String nullable;String literal;String ellipsis;String secret;
        @Column(name="amount_value") BigDecimal number;Boolean active;
        @Column(name="audit_day") LocalDate day;UUID uuid;
        @Enumerated(EnumType.STRING) Kind kind;
        @ElementCollection(fetch=FetchType.LAZY) List<String> tags=new ArrayList<>();
    }
}
