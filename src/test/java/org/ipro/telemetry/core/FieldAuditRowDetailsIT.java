package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;
import jakarta.persistence.*;
import org.hibernate.Hibernate;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.telemetry.api.FieldAudit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class FieldAuditRowDetailsIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    @Test void h2RowDetails() throws Exception {
        verify("jdbc:h2:mem:row_details_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlRowDetails() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password,Root.class,Row.class,Product.class)) {
            FieldAuditBridge.configure(Set.of(),Set.of("secret"));
            Long parent=f.tx.execute(s->{var r=new Root();r.name="parent";f.em.persist(r);return r.id;});
            Long product=f.tx.execute(s->{var p=new Product();p.code="P1";p.name="Historic product";f.em.persist(p);return p.id;});
            for(String action:new String[]{"INSERT","UPDATE","DELETE"})for(boolean rollback:new boolean[]{false,true}) {
                Long existing=action.equals("INSERT")?null:f.tx.execute(s->{var row=newRow(f,parent,product);f.em.persist(row);return row.id;});
                f.jdbc.update("DELETE FROM entity_change_log");
                Long[] captured={null};
                f.tx.executeWithoutResult(s->{
                    Row row=existing==null?newRow(f,parent,product):f.em.find(Row.class,existing);
                    if(action.equals("INSERT"))row.product=f.em.find(Product.class,product);
                    if(action.equals("UPDATE")){row.name="Renamed row";row.quantity=new BigDecimal("2.50");}
                    Root proxy=row.parent;Product reference=row.product;
                    long before=f.factory.getStatistics().getPrepareStatementCount();
                    if(action.equals("INSERT"))f.em.persist(row);else if(action.equals("DELETE"))f.em.remove(row);
                    f.em.flush();captured[0]=row.id;
                    assertThat(f.factory.getStatistics().getPrepareStatementCount()-before).as(action+" has no label SELECT").isEqualTo(1);
                    assertThat(Hibernate.isInitialized(proxy)).isFalse();
                    assertThat(Hibernate.isInitialized(reference)).isEqualTo(action.equals("INSERT"));
                    assertThat(f.count()).isZero();
                    // The publisher must retain captured values, not this detached object.
                    if(!action.equals("DELETE")){f.em.detach(row);row.name="NOT PERSISTED";row.quantity=BigDecimal.TEN;}
                    if(rollback)s.setRollbackOnly();
                });
                assertThat(f.count()).as(action+" rollback="+rollback).isEqualTo(rollback?0:1);
                if(rollback)continue;
                JsonNode summary=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).get(0);
                assertThat(summary.path("field").asText()).isEqualTo("Row");assertThat(summary.path("rows")).hasSize(1);
                JsonNode row=summary.path("rows").get(0);
                assertThat(row.path("id").asText()).isEqualTo(captured[0].toString());
                assertThat(row.path("lineNumber").asText()).isEqualTo("3");assertThat(row.path("action").asText()).isEqualTo(action);
                assertThat(row.path("name").asText()).isEqualTo(action.equals("UPDATE")?"Renamed row":"Original row");
                assertThat(row.toString()).doesNotContain("NOT PERSISTED","DO-NOT-STORE");
                assertThat(fields(row)).doesNotContain("parent");
                if(action.equals("UPDATE")){
                    assertThat(fields(row)).containsExactlyInAnyOrder("name","quantity");
                    assertThat(change(row,"name").path("old").asText()).isEqualTo("Original row");
                    assertThat(change(row,"name").path("new").asText()).isEqualTo("Renamed row");
                    assertThat(change(row,"quantity").path("new").asText()).isEqualTo("2.50");
                } else {
                    String side=action.equals("INSERT")?"new":"old",absent=action.equals("INSERT")?"old":"new";
                    assertThat(fields(row)).contains("name","lineNumber","quantity","emptyText","nullableText","product","secret");
                    assertThat(change(row,"emptyText").path(side).asText()).isEmpty();
                    assertThat(change(row,"nullableText").has(side)).isTrue();assertThat(change(row,"nullableText").path(side).isNull()).isTrue();
                    assertThat(change(row,"name").path(absent).isNull()).isTrue();
                    assertThat(change(row,"secret").path(side).asText()).isEqualTo("***");
                    var reference=change(row,"product").path(side+"Reference");
                    assertThat(reference.path("id").asText()).isEqualTo(product.toString());
                    assertThat(reference.path("type").asText()).isEqualTo("Product");
                    if(action.equals("INSERT"))assertThat(reference.path("name").asText()).isEqualTo("Historic product");
                    else {assertThat(reference.path("name").isNull()).isTrue();assertThat(reference.path("loaded").asBoolean()).isFalse();}
                }
                assertThat(f.jdbc.queryForObject("SELECT field_count FROM entity_change_log",Integer.class)).isEqualTo(1);
            }
            // Repeated reads after renaming/deleting related business records keep the stored snapshot.
            f.jdbc.update("DELETE FROM entity_change_log");
            Long rowId=f.tx.execute(s->{var row=newRow(f,parent,product);row.product=f.em.find(Product.class,product);f.em.persist(row);return row.id;});
            var historical=f.jdbc.queryForMap("SELECT id,payload FROM entity_change_log");
            String saved=f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class);
            f.tx.executeWithoutResult(s->{var row=f.em.find(Row.class,rowId);row.name="Later name";f.em.remove(row);});
            f.jdbc.update("DELETE FROM audit_detail_row");
            f.tx.executeWithoutResult(s->{var p=f.em.find(Product.class,product);p.name="Later product";f.em.remove(p);});
            assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",String.class,historical.get("id"))).isEqualTo(saved);
            assertThat(saved).contains("Historic product","Original row").doesNotContain("Later name","Later product");

            f.jdbc.update("DELETE FROM entity_change_log");
            f.tx.executeWithoutResult(s->{for(int i=0;i<2;i++){var row=newRow(f,parent,null);row.lineNumber=i+1;f.em.persist(row);}});
            var summary=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).get(0);
            assertThat(summary.path("rows")).hasSize(2);assertThat(summary.path("added").asInt()).isEqualTo(2);
            assertThat(summary.path("rows").get(0).path("id").asText()).isNotEqualTo(summary.path("rows").get(1).path("id").asText());
            // Masking applies to both the field list and the duplicate historical row header.
            f.jdbc.update("DELETE FROM entity_change_log");FieldAuditBridge.configure(Set.of(),Set.of("name","lineNumber","secret","product"));
            f.tx.executeWithoutResult(s->{var row=newRow(f,parent,null);f.em.persist(row);});
            var masked=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).get(0).path("rows").get(0);
            assertThat(masked.path("name").isNull()).isTrue();assertThat(masked.path("lineNumber").isNull()).isTrue();
            assertThat(change(masked,"name").path("new").asText()).isEqualTo("***");
            assertThat(masked.toString()).doesNotContain("Original row","DO-NOT-STORE");
            assertThat(f.sink.getState().failedBatches()).isZero();
        }
    }
    private static Row newRow(FieldAuditTransactionsIT.Fixture f,Long parent,Long product) {
        var row=new Row();row.parent=f.em.getReference(Root.class,parent);row.product=product==null?null:f.em.getReference(Product.class,product);
        row.lineNumber=3;row.name="Original row";row.quantity=new BigDecimal("1.25");row.emptyText="";row.secret="DO-NOT-STORE";return row;
    }
    private static java.util.List<String> fields(JsonNode row){return java.util.stream.StreamSupport.stream(row.path("changes").spliterator(),false).map(c->c.path("field").asText()).toList();}
    private static JsonNode change(JsonNode row,String field){for(var change:row.path("changes"))if(change.path("field").asText().equals(field))return change;throw new AssertionError(field);}

    @Entity(name="AuditDetailRoot") @Table(name="audit_detail_root") @FieldAudit
    public static class Root {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;String name;}
    @Entity(name="AuditDetailProduct") @Table(name="audit_detail_product")
    public static class Product {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;String code;String name;}
    @Entity(name="AuditDetailRow") @Table(name="audit_detail_row")
    @TableSectionMetadata(parentEntity=Root.class,parentField="parent",lineNumberField="lineNumber")
    public static class Row {
        @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;
        @ManyToOne(fetch=FetchType.LAZY) Root parent;
        @ManyToOne(fetch=FetchType.LAZY) Product product;
        Integer lineNumber;String name;BigDecimal quantity;String emptyText;String nullableText;String secret;
        public String getDisplayName(){throw new AssertionError("business getter must not be called");}
    }
}
