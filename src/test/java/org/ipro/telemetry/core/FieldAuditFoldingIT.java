package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;
import jakarta.persistence.*;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.telemetry.core.FieldAuditRowDetailsIT.Root;
import org.ipro.telemetry.core.FieldAuditRowDetailsIT.Row;
import org.ipro.telemetry.core.FieldAuditRowDetailsIT.Product;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class FieldAuditFoldingIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    @Test void h2Folding() throws Exception {
        verify("jdbc:h2:mem:fold_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlFolding() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password,Root.class,Row.class,Product.class,OtherRow.class)) {
            FieldAuditBridge.configure(Set.of(),Set.of("secret"));
            Long parent=f.tx.execute(s->{var root=new Root();root.name="Root A";f.em.persist(root);return root.id;});
            Long first=product(f,"P1"),second=product(f,"P2");
            for(String sequence:new String[]{"UU","IU","UD","ID","IUD","UUU"})
                for(boolean operation:new boolean[]{false,true})for(boolean rollback:new boolean[]{false,true}) {
                    Long existing=sequence.startsWith("I")?null:seed(f,parent,first);
                    f.jdbc.update("DELETE FROM entity_change_log");
                    f.tx.executeWithoutResult(status->{
                        try(var scope=operation?f.operations.beginOperation("fold:"+sequence):null) {
                            Row row=existing==null?row(f,parent,first):f.em.find(Row.class,existing);
                            int updates=0;
                            for(char action:sequence.toCharArray()) {
                                long before=f.factory.getStatistics().getPrepareStatementCount();
                                if(action=='I')f.em.persist(row);
                                else if(action=='D')f.em.remove(row);
                                else {
                                    updates++;row.name=updates==1?"B":"C";row.quantity=BigDecimal.valueOf(updates+1);
                                    row.lineNumber=updates+1;row.secret="MASKED-"+updates;
                                    row.product=updates==1?f.em.getReference(Product.class,second):null;
                                }
                                f.em.flush();assertThat(f.factory.getStatistics().getPrepareStatementCount()-before).isEqualTo(1);
                                assertThat(f.count()).isZero();
                            }
                        }
                        if(rollback)status.setRollbackOnly();
                    });
                    boolean cancelled=sequence.startsWith("I")&&sequence.endsWith("D");
                    assertThat(f.count()).as(sequence+" operation="+operation+" rollback="+rollback).isEqualTo(rollback||cancelled?0:1);
                    if(rollback||cancelled)continue;
                    JsonNode section=payload(f).get(0),detail=section.path("rows").get(0);
                    assertThat(section.path("rows")).hasSize(1);
                    String action=sequence.startsWith("I")?"INSERT":sequence.endsWith("D")?"DELETE":"UPDATE";
                    assertThat(detail.path("action").asText()).isEqualTo(action);
                    assertThat(section.path(action.equals("INSERT")?"added":action.equals("DELETE")?"removed":"changed").asInt()).isEqualTo(1);
                    assertThat(section.path("added").asInt()+section.path("removed").asInt()+section.path("changed").asInt()).isEqualTo(1);
                    var name=change(detail,"name");
                    assertThat(name.path("oldValue").path("kind").asText()).isEqualTo(action.equals("INSERT")?"ABSENT":"SCALAR");
                    assertThat(name.path("newValue").path("kind").asText()).isEqualTo(action.equals("DELETE")?"ABSENT":"SCALAR");
                    if(action.equals("INSERT"))assertThat(name.path("old").isNull()).isTrue();else assertThat(name.path("old").asText()).isEqualTo("A");
                    if(action.equals("DELETE")){
                        assertThat(name.path("new").isNull()).isTrue();assertThat(detail.path("name").asText()).isEqualTo("A");
                        assertThat(detail.path("lineNumber").asText()).isEqualTo("1");
                        assertThat(change(detail,"quantity").path("old").asText()).isEqualTo("1.00");
                    } else {
                        assertThat(name.path("new").asText()).isEqualTo(sequence.equals("IU")?"B":"C");
                        assertThat(detail.path("name").asText()).isEqualTo(name.path("new").asText());
                    }
                    var reference=change(detail,"product");
                    assertThat(reference.path("oldValue").path("kind").asText()).isEqualTo(action.equals("INSERT")?"ABSENT":"REFERENCE");
                    if(!action.equals("INSERT"))assertThat(reference.path("oldReference").path("id").asText()).isEqualTo(first.toString());
                    if(sequence.equals("UU")||sequence.equals("UUU")){
                        assertThat(reference.path("new").isNull()).isTrue();assertThat(reference.has("newReference")).isFalse();
                        assertThat(reference.path("newValue").path("kind").asText()).isEqualTo("NULL");
                    }
                    assertThat(detail.toString()).doesNotContain("MASKED-");
                }
            mixedAndIsolation(f,parent,first);
            boundaries(f,parent,first);
            scalarFolding(f,parent);
            assertThat(f.sink.getState().failedBatches()).isZero();
        }
    }
    private void mixedAndIsolation(FieldAuditTransactionsIT.Fixture f,Long parent,Long product) throws Exception {
        Long otherParent=f.tx.execute(s->{var root=new Root();root.name="Other";f.em.persist(root);return root.id;});
        Long update=seed(f,parent,product),deleted=seed(f,parent,product);
        f.jdbc.update("DELETE FROM entity_change_log");
        f.tx.executeWithoutResult(s->{
            var u=f.em.find(Row.class,update);u.name="B";f.em.flush();u.name="C";f.em.flush();
            f.em.remove(f.em.find(Row.class,deleted));
            var inserted=row(f,parent,product);f.em.persist(inserted);inserted.name="final insert";f.em.flush();
            var cancelled=row(f,parent,product);f.em.persist(cancelled);f.em.flush();f.em.remove(cancelled);f.em.flush();
            var other=new OtherRow();other.parent=f.em.getReference(Root.class,parent);other.value="other section";f.em.persist(other);
            f.em.persist(row(f,otherParent,product));
        });
        assertThat(f.count()).isEqualTo(2);
        JsonNode root=JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity_id=?",String.class,parent.toString()));
        assertThat(root).hasSize(2);
        for(var section:root)if(section.path("field").asText().equals("Row")) {
            assertThat(section.path("rows")).hasSize(3);
            for(String counter:new String[]{"added","removed","changed"})assertThat(section.path(counter).asInt()).isEqualTo(1);
        } else assertThat(section.path("rows")).hasSize(1);
    }
    private void boundaries(FieldAuditTransactionsIT.Fixture f,Long parent,Long product) throws Exception {
        Long id=seed(f,parent,product);f.jdbc.update("DELETE FROM entity_change_log");
        f.tx.executeWithoutResult(s->{
            for(String name:new String[]{"B","C"})try(var scope=f.operations.beginOperation("separate:"+name)){
                f.em.find(Row.class,id).name=name;f.em.flush();
            }
        });
        assertThat(f.count()).isEqualTo(2); // Two operations in the same transaction remain distinct.
        f.jdbc.update("DELETE FROM entity_change_log");
        try(var scope=f.operations.beginOperation("two transactions")) {
            f.tx.executeWithoutResult(s->{f.em.find(Row.class,id).name="D";f.em.flush();});
            f.tx.executeWithoutResult(s->{f.em.find(Row.class,id).name="E";f.em.flush();});
        }
        assertThat(f.count()).isEqualTo(2);
        for(boolean rollback:new boolean[]{false,true}) {
            f.jdbc.update("DELETE FROM entity_change_log");
            try(var session=f.factory.openSession()) {
                var transaction=session.beginTransaction();var row=session.find(Row.class,id);
                row.name="native B";session.flush();row.name="native C";session.flush();assertThat(f.count()).isZero();
                if(rollback)transaction.rollback();else transaction.commit();
            }
            assertThat(f.count()).isEqualTo(rollback?0:1);
            if(!rollback)assertThat(payload(f).get(0).path("rows")).hasSize(1);
        }
    }
    private void scalarFolding(FieldAuditTransactionsIT.Fixture f,Long parent) throws Exception {
        f.jdbc.update("DELETE FROM entity_change_log");
        f.tx.executeWithoutResult(s->{var root=f.em.find(Root.class,parent);root.name="Root B";f.em.flush();root.name="Root C";f.em.flush();});
        var fields=payload(f);assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("old").asText()).isEqualTo("Root A");assertThat(fields.get(0).path("new").asText()).isEqualTo("Root C");
    }
    private static Long product(FieldAuditTransactionsIT.Fixture f,String code){return f.tx.execute(s->{var p=new Product();p.code=code;p.name=code;f.em.persist(p);return p.id;});}
    private static Long seed(FieldAuditTransactionsIT.Fixture f,Long parent,Long product){return f.tx.execute(s->{var row=row(f,parent,product);f.em.persist(row);return row.id;});}
    private static Row row(FieldAuditTransactionsIT.Fixture f,Long parent,Long product){var row=new Row();row.parent=f.em.getReference(Root.class,parent);row.product=f.em.getReference(Product.class,product);row.name="A";row.lineNumber=1;row.quantity=BigDecimal.ONE;row.secret="MASKED-original";return row;}
    private static JsonNode payload(FieldAuditTransactionsIT.Fixture f) throws Exception{return JSON.readTree(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class));}
    private static JsonNode change(JsonNode row,String field){for(var value:row.path("changes"))if(value.path("field").asText().equals(field))return value;throw new AssertionError(field);}
    @Entity(name="AuditFoldOtherRow") @Table(name="audit_fold_other_row")
    @TableSectionMetadata(parentEntity=Root.class,parentField="parent")
    public static class OtherRow {@Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id;@ManyToOne(fetch=FetchType.LAZY) Root parent;@Column(name="row_value") String value;}
}
