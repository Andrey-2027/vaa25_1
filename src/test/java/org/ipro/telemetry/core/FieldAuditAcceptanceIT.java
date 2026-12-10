package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import java.math.BigDecimal;
import java.util.*;
import org.hibernate.Hibernate;
import org.ip.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Real application mappings, real Hibernate events/commit and durable audit storage. */
class FieldAuditAcceptanceIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Class<?>[] MODEL={PrdSpec.class,PrdSpecMtr.class,PrdSpecOper.class,Journal.class,
            Nomenclature.class,NomAttributeValue.class,AttributeType.class,AttributeValue.class,
            UnitOfMeasurement.class,GroupNom.class,Oper.class,Workshop.class,Branch.class};
    @Test void h2ApplicationHistoryAcceptance() throws Exception {
        verify("jdbc:h2:mem:accept_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlApplicationHistoryAcceptance() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password,MODEL)) {
            FieldAuditBridge.configure(Set.of(),Set.of());
            var seed=f.tx.execute(s->{
                var unit=new UnitOfMeasurement("pcs","Pieces","P");f.em.persist(unit);
                var journal=new Journal();journal.setCode("J");journal.setName("Journal");f.em.persist(journal);
                var specNom=new Nomenclature("SPEC-NOM","Original specification name",unit);f.em.persist(specNom);
                var attributeNom=new Nomenclature("ATTR-NOM","Original attribute owner",unit);f.em.persist(attributeNom);
                var type=new AttributeType("COLOR","Color",AttributeValueType.STRING);f.em.persist(type);
                var red=new AttributeValue(type,"red","Historic red","RED",null);f.em.persist(red);
                var blue=new AttributeValue(type,"blue","Historic blue","BLUE",null);f.em.persist(blue);
                return new Seed(journal.getId(),specNom.getId(),attributeNom.getId(),type.getId(),red.getId(),blue.getId());
            });
            Properties properties=new Properties();try(var input=java.nio.file.Files.newBufferedReader(java.nio.file.Path.of("src/main/resources/application.properties"))){properties.load(input);}
            Set<String> audited=Set.of(properties.getProperty("ipro.telemetry.field-audit.entities").split(","));
            assertThat(audited).contains("PrdSpec","Nomenclature").doesNotContain("PrdSpecMtr","PrdSpecOper","NomAttributeValue");
            FieldAuditBridge.configure(audited,Set.of("comment","route"));
            specification(f,seed);
            attributes(f,seed,audited);
            realRowLimit(f,seed);
            assertThat(f.sink.getState().failedBatches()).isZero();
        }
    }
    private void specification(FieldAuditTransactionsIT.Fixture f,Seed seed) throws Exception {
        f.jdbc.update("DELETE FROM entity_change_log");
        long[] ids=new long[3];
        FieldAuditCorrelation[] correlation={null};
        f.tx.executeWithoutResult(s->{try(var scope=f.operations.beginOperation("accept:specification")){
            correlation[0]=FieldAuditCorrelation.of(f.operations.currentOperation());
            var nominal=f.em.find(Nomenclature.class,seed.specNom());var journal=f.em.find(Journal.class,seed.journal());
            var spec=new PrdSpec();spec.setCodeSpec("SPEC-1");spec.setNomenclature(nominal);spec.setJournal(journal);spec.setComment("DO-NOT-STORE-COMMENT");
            long before=sql(f);f.em.persist(spec);
            var material=new PrdSpecMtr();material.setPrdSpec(spec);material.setTypeMtr(1);material.setLineNumber(1);material.setNomenclature(nominal);material.setQt(new BigDecimal("1.000"));f.em.persist(material);
            var operation=new PrdSpecOper();operation.setPrdSpec(spec);operation.setOrder(1);operation.setRoute("DO-NOT-STORE-ROUTE");f.em.persist(operation);f.em.flush();
            assertThat(sql(f)-before).as("three INSERTs; no audit label SELECT").isEqualTo(3);assertThat(f.count()).isZero();
            ids[0]=spec.getId();ids[1]=material.getId();ids[2]=operation.getId();
        }});
        assertThat(f.count()).isEqualTo(1);
        var stored=f.jdbc.queryForMap("SELECT id,entity,entity_id,record_code,record_name,payload_version,operation_id,instance_id,run_id FROM entity_change_log");
        assertThat(stored.get("operation_id")).isEqualTo(correlation[0].operationId());
        assertThat(stored.get("instance_id")).isEqualTo(correlation[0].instanceId());assertThat(stored.get("run_id")).isEqualTo(correlation[0].runId());
        assertThat(stored.get("entity")).isEqualTo("PrdSpec");assertThat(stored.get("entity_id")).isEqualTo(String.valueOf(ids[0]));
        assertThat(stored.get("record_code")).isEqualTo("SPEC-1");assertThat(stored.get("record_name")).isEqualTo("Original specification name");
        assertThat(((Number)stored.get("payload_version")).intValue()).isEqualTo(2);
        String original=payload(f);var insert=JSON.readTree(original);
        assertThat(original).doesNotContain("DO-NOT-STORE","PersistentBag");
        assertThat(names(insert)).doesNotContain("materials","operations");
        assertThat(field(insert,"comment").path("newValue").path("kind").asText()).isEqualTo("MASKED");
        var material=row(insert,"PrdSpecMtr");assertThat(material.path("id").asText()).isEqualTo(String.valueOf(ids[1]));
        assertThat(material.path("lineNumber").asText()).isEqualTo("1");assertThat(field(material.path("changes"),"qt").path("new").asText()).isEqualTo("1.000");
        assertThat(field(material.path("changes"),"nomenclature").path("newReference").path("name").asText()).isEqualTo("Original specification name");
        assertThat(row(insert,"PrdSpecOper").path("lineNumber").asText()).isEqualTo("1");

        f.jdbc.update("DELETE FROM entity_change_log WHERE id<>?",stored.get("id"));
        f.tx.executeWithoutResult(s->{try(var scope=f.operations.beginOperation("accept:repeat")){
            correlation[0]=FieldAuditCorrelation.of(f.operations.currentOperation());
            var value=f.em.find(PrdSpecMtr.class,ids[1]);var parent=value.getPrdSpec();var reference=value.getNomenclature();
            assertThat(Hibernate.isInitialized(parent)).isFalse();assertThat(Hibernate.isInitialized(reference)).isFalse();
            long before=sql(f);value.setQt(new BigDecimal("2.000"));f.em.flush();value.setQt(new BigDecimal("3.000"));f.em.flush();
            assertThat(sql(f)-before).isEqualTo(2);assertThat(Hibernate.isInitialized(parent)).isFalse();assertThat(Hibernate.isInitialized(reference)).isFalse();
        }});
        var updated=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE change_type='UPDATE'",String.class));
        assertThat(f.jdbc.queryForObject("SELECT operation_id FROM entity_change_log WHERE change_type='UPDATE'",String.class)).isEqualTo(correlation[0].operationId());
        var summary=field(updated,"PrdSpecMtr");assertThat(summary.path("changed").asInt()).isEqualTo(1);assertThat(summary.path("rows")).hasSize(1);
        var quantity=field(summary.path("rows").get(0).path("changes"),"qt");
        assertThat(quantity.path("old").asText()).isEqualTo("1.000");assertThat(quantity.path("new").asText()).isEqualTo("3.000");
        assertThat(quantity.path("newValue").path("type").asText()).isEqualTo("NUMBER");

        for(String action:List.of("INSERT","UPDATE","DELETE")){
            long count=f.count();f.tx.executeWithoutResult(s->{try(var scope=f.operations.beginOperation("accept:rollback:"+action)){
                PrdSpecMtr value;
                if(action.equals("INSERT")){value=new PrdSpecMtr();value.setPrdSpec(f.em.getReference(PrdSpec.class,ids[0]));value.setTypeMtr(1);value.setQt(BigDecimal.ONE);}
                else value=f.em.find(PrdSpecMtr.class,ids[1]);
                long before=sql(f);if(action.equals("INSERT"))f.em.persist(value);else if(action.equals("DELETE"))f.em.remove(value);else value.setQt(BigDecimal.TEN);
                f.em.flush();assertThat(sql(f)-before).isEqualTo(1);assertThat(f.count()).isEqualTo(count);s.setRollbackOnly();
            }});
            assertThat(f.count()).isEqualTo(count);assertThat(f.jdbc.queryForObject("SELECT qt FROM prd_spec_mtr WHERE id=?",BigDecimal.class,ids[1])).isEqualByComparingTo("3");
        }
        f.tx.executeWithoutResult(s->{var value=f.em.find(PrdSpecMtr.class,ids[1]);value.setQt(new BigDecimal("4.000"));f.em.flush();f.em.remove(value);f.em.flush();});
        var deleted=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=(SELECT max(id) FROM entity_change_log)",String.class));
        assertThat(field(deleted,"PrdSpecMtr").path("removed").asInt()).isEqualTo(1);
        quantity=field(row(deleted,"PrdSpecMtr").path("changes"),"qt");assertThat(quantity.path("old").asText()).isEqualTo("3.000");assertThat(quantity.path("newValue").path("kind").asText()).isEqualTo("ABSENT");
        f.tx.executeWithoutResult(s->{var nominal=f.em.find(Nomenclature.class,seed.specNom());nominal.setName("Later name");var spec=f.em.find(PrdSpec.class,ids[0]);spec.setCodeSpec("RENAMED");});
        f.tx.executeWithoutResult(s->f.em.remove(f.em.find(PrdSpec.class,ids[0]))); // Actual cascade removes the remaining operation row.
        f.tx.executeWithoutResult(s->f.em.remove(f.em.find(Nomenclature.class,seed.specNom())));
        assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",String.class,stored.get("id"))).isEqualTo(original);
        assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log WHERE id=?",String.class,stored.get("id"))).isEqualTo("Original specification name");
    }
    private void attributes(FieldAuditTransactionsIT.Fixture f,Seed seed,Set<String> audited) throws Exception {
        f.jdbc.update("DELETE FROM entity_change_log");
        Long id=f.tx.execute(s->{var owner=f.em.find(Nomenclature.class,seed.attributeNom());
            var row=new NomAttributeValue(owner,f.em.find(AttributeType.class,seed.type()),f.em.find(AttributeValue.class,seed.red()));
            long before=sql(f);f.em.persist(row);f.em.flush();assertThat(sql(f)-before).isEqualTo(1);return row.getId();});
        assertThat(f.count()).isEqualTo(1);assertThat(f.jdbc.queryForObject("SELECT entity FROM entity_change_log",String.class)).isEqualTo("Nomenclature");
        var inserted=JSON.readTree(payload(f));var reference=field(row(inserted,"NomAttributeValue").path("changes"),"attrValue").path("newReference");
        assertThat(reference.path("name").asText()).isEqualTo("Historic red");
        assertThat(row(inserted,"NomAttributeValue").path("name").asText()).isEqualTo("Color");
        assertThat(row(inserted,"NomAttributeValue").path("code").asText()).isEqualTo("ATTR-NOM");
        assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log",String.class)).isEqualTo("Original attribute owner");
        f.jdbc.update("DELETE FROM entity_change_log");
        f.tx.executeWithoutResult(s->{var value=f.em.find(NomAttributeValue.class,id);var parent=value.getNomenclature();var old=value.getAttrValue();
            var blue=f.em.getReference(AttributeValue.class,seed.blue());long before=sql(f);value.setAttrValue(blue);f.em.flush();
            assertThat(sql(f)-before).isEqualTo(1);assertThat(Hibernate.isInitialized(parent)).isFalse();assertThat(Hibernate.isInitialized(old)).isFalse();assertThat(Hibernate.isInitialized(blue)).isFalse();});
        var change=field(row(JSON.readTree(payload(f)),"NomAttributeValue").path("changes"),"attrValue");
        assertThat(change.path("oldReference").path("id").asText()).isEqualTo(seed.red().toString());assertThat(change.path("newReference").path("id").asText()).isEqualTo(seed.blue().toString());
        f.jdbc.update("DELETE FROM entity_change_log");
        f.tx.executeWithoutResult(s->{f.em.remove(f.em.find(NomAttributeValue.class,id));f.em.flush();s.setRollbackOnly();});assertThat(f.count()).isZero();
        f.tx.executeWithoutResult(s->f.em.remove(f.em.find(NomAttributeValue.class,id)));
        var removed=row(JSON.readTree(payload(f)),"NomAttributeValue");assertThat(removed.path("action").asText()).isEqualTo("DELETE");
        assertThat(field(removed.path("changes"),"attrValue").path("oldReference").path("id").asText()).isEqualTo(seed.blue().toString());
        f.jdbc.update("DELETE FROM entity_change_log");FieldAuditBridge.configure(audited,Set.of("comment","route","attrType"));
        try {
            f.tx.executeWithoutResult(s->{var value=new NomAttributeValue(f.em.find(Nomenclature.class,seed.attributeNom()),
                    f.em.find(AttributeType.class,seed.type()),f.em.find(AttributeValue.class,seed.red()));
                long before=sql(f);f.em.persist(value);f.em.flush();assertThat(sql(f)-before).isEqualTo(1);});
            String payload=payload(f);var masked=row(JSON.readTree(payload),"NomAttributeValue");
            assertThat(masked.path("name").isNull()).isTrue();assertThat(payload).doesNotContain("Color");
            assertThat(field(masked.path("changes"),"attrType").path("newValue").path("kind").asText()).isEqualTo("MASKED");
            assertThat(field(masked.path("changes"),"attrType").has("newReference")).isFalse();
        } finally {FieldAuditBridge.configure(audited,Set.of("comment","route"));}
    }
    private void realRowLimit(FieldAuditTransactionsIT.Fixture f,Seed seed) throws Exception {
        Long owner=f.tx.execute(s->{var spec=new PrdSpec();spec.setCodeSpec("LIMIT");spec.setJournal(f.em.getReference(Journal.class,seed.journal()));
            spec.setNomenclature(f.em.getReference(Nomenclature.class,seed.attributeNom()));f.em.persist(spec);return spec.getId();});
        f.jdbc.update("DELETE FROM entity_change_log");
        f.tx.executeWithoutResult(s->{try(var scope=f.operations.beginOperation("accept:205 real rows")){
            var parent=f.em.getReference(PrdSpec.class,owner);long before=sql(f);PrdSpecMtr first=null,last=null;
            for(int i=1;i<=205;i++){var value=new PrdSpecMtr();value.setPrdSpec(parent);value.setTypeMtr(1);value.setLineNumber(i);value.setQt(BigDecimal.ONE);f.em.persist(value);if(i==1)first=value;last=value;}
            f.em.flush();last.setQt(BigDecimal.TEN);f.em.flush(); // A detail beyond 200 still folds correctly.
            f.em.remove(last);f.em.remove(first);f.em.flush();
            assertThat(sql(f)-before).isEqualTo(208);assertThat(Hibernate.isInitialized(parent)).isFalse();assertThat(f.count()).isZero();
        }});
        assertThat(f.count()).isEqualTo(1);assertThat(f.jdbc.queryForObject("SELECT count(*) FROM prd_spec_mtr WHERE prd_spec_id=?",Integer.class,owner)).isEqualTo(203);
        var section=field(JSON.readTree(payload(f)),"PrdSpecMtr");assertThat(section.path("added").asInt()).isEqualTo(203);
        assertThat(section.path("removed").asInt()).isZero();assertThat(section.path("changed").asInt()).isZero();
        int kept=section.path("storedRows").asInt();assertThat(kept).isBetween(1,199);
        assertThat(section.path("totalRows").asInt()).isEqualTo(203);assertThat(section.path("omittedRows").asInt()).isEqualTo(203-kept);
        assertThat(section.path("rows")).hasSize(kept);assertThat(section.path("rowsTruncated").asBoolean()).isTrue();
        assertThat(f.jdbc.queryForObject("SELECT payload_version FROM entity_change_log",Integer.class)).isEqualTo(2);
    }
    private static long sql(FieldAuditTransactionsIT.Fixture f){return f.factory.getStatistics().getPrepareStatementCount();}
    private static String payload(FieldAuditTransactionsIT.Fixture f){
        String payload=f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class);
        var summary=org.ipro.telemetry.api.FieldHistoryDetailsReader.summarize(1,2,payload);
        var details=org.ipro.telemetry.api.FieldHistoryDetailsReader.read(2,payload);
        assertThat(summary.state()).isEqualTo(org.ipro.telemetry.api.FieldHistory.SummaryState.READABLE);
        assertThat(summary.sections()).hasSameSizeAs(details.sections());
        for(int i=0;i<summary.sections().size();i++){
            assertThat(summary.sections().get(i).path()).isEqualTo(details.sections().get(i).path());
            assertThat(summary.sections().get(i).rows()).isEqualTo(details.sections().get(i).rows());
        }
        return payload;
    }
    private static JsonNode field(JsonNode fields,String name){for(var value:fields)if(value.path("field").asText().equals(name))return value;throw new AssertionError("Missing field "+name);}
    private static JsonNode row(JsonNode fields,String section){return field(fields,section).path("rows").get(0);}
    private static List<String> names(JsonNode fields){List<String> result=new ArrayList<>();fields.forEach(field->result.add(field.path("field").asText()));return result;}
    private record Seed(Long journal,Long specNom,Long attributeNom,Long type,Long red,Long blue) { }
}
