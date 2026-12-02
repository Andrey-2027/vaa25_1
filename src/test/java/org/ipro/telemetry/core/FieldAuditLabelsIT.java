package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import jakarta.persistence.*;
import org.hibernate.Hibernate;
import org.ipro.telemetry.api.DeclaredNameSource;
import org.ipro.telemetry.api.FieldAudit;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.metadata.annotation.RlsLabels;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.fasterxml.jackson.databind.ObjectMapper;

class FieldAuditLabelsIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    @Test void h2LabelsReferencesAndNoExtraSql() throws Exception {
        verify("jdbc:h2:mem:labels_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlLabelsReferencesAndNoExtraSql() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password,Named.class,Line.class,Captioned.class)) {
            // Calling the legacy bridge is forbidden: it may invoke business getters/lazy associations.
            DeclaredNameSource unsafe=entity->{throw new AssertionError("legacy name callback used during flush");};
            DeclaredNameBridge.install(unsafe);
            try {
                Named target=f.tx.execute(s->{var n=new Named("T1","Старое имя ссылки");f.em.persist(n);return n;});
                Named other=f.tx.execute(s->{var n=new Named("T2","Другая ссылка");f.em.persist(n);return n;});
                f.jdbc.update("DELETE FROM entity_change_log");
                Named root=f.tx.execute(s->{
                    var n=new Named("R1","Первое имя");n.link=f.em.find(Named.class,target.id);
                    long sql=f.factory.getStatistics().getPrepareStatementCount();f.em.persist(n);f.em.flush();
                    assertThat(f.factory.getStatistics().getPrepareStatementCount()-sql).as("INSERT only; no name getters").isEqualTo(1);return n;
                });
                var insert=f.jdbc.queryForMap("SELECT * FROM entity_change_log WHERE entity_id=?",root.id.toString());
                assertThat(insert.get("record_code")).isEqualTo("R1");assertThat(insert.get("record_name")).isEqualTo("Первое имя");
                String original=json(insert.get("payload"));var ref=field(original,"link").path("newReference");
                assertThat(((Number)insert.get("field_count")).intValue()).isEqualTo(JSON.readTree(original).size());
                assertThat(original).doesNotContain("\"field\":\"recordName\"","\"field\":\"recordCode\"");
                assertThat(ref.path("type").asText()).isEqualTo("Named");assertThat(ref.path("id").asText()).isEqualTo(target.id.toString());
                assertThat(ref.path("name").asText()).isEqualTo("Старое имя ссылки");
                assertThat(field(original,"link").path("new").asText()).contains("Старое имя ссылки");

                f.tx.executeWithoutResult(s->{
                    var n=f.em.find(Named.class,root.id);assertThat(Hibernate.isInitialized(n.link)).isFalse();
                    Named previous=n.link;Named next=f.em.getReference(Named.class,other.id);n.link=next;n.name="Новое имя";
                    long sql=f.factory.getStatistics().getPrepareStatementCount();f.em.flush();
                    assertThat(f.factory.getStatistics().getPrepareStatementCount()-sql).as("UPDATE only; neither proxy initialized").isEqualTo(1);
                    assertThat(Hibernate.isInitialized(previous)).isFalse();assertThat(Hibernate.isInitialized(next)).isFalse();
                });
                String update=f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity_id=? AND change_type='UPDATE'",String.class,root.id.toString());
                assertThat(field(update,"link").path("oldReference").path("id").asText()).isEqualTo(target.id.toString());
                assertThat(field(update,"link").path("newReference").path("name").isNull()).isTrue();
                assertThat(field(update,"link").path("newReference").path("loaded").asBoolean()).isFalse();
                f.tx.executeWithoutResult(s->{var t=f.em.find(Named.class,target.id);t.name="Позднее переименование";f.em.remove(t);});
                assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",String.class,insert.get("id"))).isEqualTo(original);
                f.tx.executeWithoutResult(s->f.em.remove(f.em.find(Named.class,root.id)));
                assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log WHERE entity_id=? AND change_type='DELETE'",String.class,root.id.toString())).isEqualTo("Новое имя");
                assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log WHERE id=?",String.class,insert.get("id"))).isEqualTo("Первое имя");

                maskedLabelsAndReferences(f,other.id);
                annotatedLabelPaths(f,other.id);
                boundedUnicodeLabels(f);
                declaredNameIsPersistedFromState(f);
                sectionParentDoesNotInitialize(f,other.id);
                migrationAndOldConstructor(f);
            } finally {DeclaredNameBridge.uninstall(unsafe);}
        }
    }
    private void maskedLabelsAndReferences(FieldAuditTransactionsIT.Fixture f,Long target) throws Exception {
        FieldAuditBridge.configure(Set.of("SettingValue"),Set.of("name","secretLink"));
        try {
            Named n=f.tx.execute(s->{var item=new Named("MASK","DO-NOT-STORE");item.secretLink=f.em.find(Named.class,target);f.em.persist(item);return item;});
            var row=f.jdbc.queryForMap("SELECT record_name,payload FROM entity_change_log WHERE entity_id=? AND entity='Named'",n.id.toString());
            assertThat(row.get("record_name")).isNull();assertThat(json(row.get("payload"))).doesNotContain("DO-NOT-STORE","Другая ссылка");
            var secret=field(json(row.get("payload")),"secretLink");assertThat(secret.path("new").asText()).isEqualTo("***");assertThat(secret.has("newReference")).isFalse();
        } finally {FieldAuditBridge.configure(Set.of("SettingValue"),Set.of());}
    }
    private void sectionParentDoesNotInitialize(FieldAuditTransactionsIT.Fixture f,Long id) {
        f.tx.executeWithoutResult(s->{var parent=f.em.getReference(Named.class,id);var line=new Line();line.parent=parent;line.value="row";
            long sql=f.factory.getStatistics().getPrepareStatementCount();f.em.persist(line);f.em.flush();
            assertThat(f.factory.getStatistics().getPrepareStatementCount()-sql).isEqualTo(1);assertThat(Hibernate.isInitialized(parent)).isFalse();});
        var row=f.jdbc.queryForMap("SELECT record_code,record_name,payload FROM entity_change_log WHERE entity='Named' AND entity_id=? AND CAST(payload AS varchar) LIKE ?",id.toString(),"%Line%");
        assertThat(row.get("record_code")).isNull();assertThat(row.get("record_name")).isNull();
    }
    private void annotatedLabelPaths(FieldAuditTransactionsIT.Fixture f,Long id) {
        f.tx.executeWithoutResult(s->{
            Named proxy=f.em.getReference(Named.class,id);long sql=f.factory.getStatistics().getPrepareStatementCount();
            var partial=FieldAuditLabels.label(Alias.class,Map.of("codeSpec","SP-1","nomenclature",proxy));
            assertThat(partial.code()).isEqualTo("SP-1");assertThat(partial.name()).isNull();
            assertThat(Hibernate.isInitialized(proxy)).isFalse();assertThat(f.factory.getStatistics().getPrepareStatementCount()).isEqualTo(sql);
            Hibernate.initialize(proxy);sql=f.factory.getStatistics().getPrepareStatementCount();
            var loaded=FieldAuditLabels.label(Alias.class,Map.of("codeSpec","SP-1","nomenclature",proxy));
            assertThat(loaded.name()).isEqualTo("Другая ссылка");assertThat(f.factory.getStatistics().getPrepareStatementCount()).isEqualTo(sql);
        });
    }
    @RlsLabels(code="codeSpec",name="nomenclature.name")
    static class Alias { }
    private void boundedUnicodeLabels(FieldAuditTransactionsIT.Fixture f) {
        var item=f.tx.execute(s->{var n=new Named("C".repeat(250),"a".repeat(496)+"😀tail");f.em.persist(n);return n;});
        var row=f.jdbc.queryForMap("SELECT record_code,record_name FROM entity_change_log WHERE entity='Named' AND entity_id=?",item.id.toString());
        assertThat(row.get("record_code").toString()).hasSize(200).endsWith("...");
        assertThat(row.get("record_name")).isEqualTo("a".repeat(496)+"...");
    }
    private void declaredNameIsPersistedFromState(FieldAuditTransactionsIT.Fixture f) {
        DeclaredNameSource captured=new DeclaredNameSource(){
            @Override public String declaredName(Object value){throw new AssertionError("Only captured state is allowed");}
            @Override public String declaredName(Class<?> type,Map<String,?> state){
                if(type!=Captioned.class)return null;
                assertThat(state.get("title")).isInstanceOf(String.class);
                return state.get("code")+" — "+state.get("title");
            }
        };
        DeclaredNameBridge.install(captured);
        try{
            Captioned item=f.tx.execute(s->{var c=new Captioned();c.code="D1";c.title="Объявленное имя";
                long sql=f.factory.getStatistics().getPrepareStatementCount();f.em.persist(c);f.em.flush();
                assertThat(f.factory.getStatistics().getPrepareStatementCount()-sql).isEqualTo(1);return c;});
            assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log WHERE entity='Captioned' AND entity_id=?",String.class,item.id.toString()))
                    .isEqualTo("D1 — Объявленное имя");
        }finally{DeclaredNameBridge.uninstall(captured);}
    }
    private void migrationAndOldConstructor(FieldAuditTransactionsIT.Fixture f) throws Exception {
        f.jdbc.execute("ALTER TABLE entity_change_log DROP COLUMN record_code");f.jdbc.execute("ALTER TABLE entity_change_log DROP COLUMN record_name");
        for(int n=0;n<2;n++)try(var c=f.source.getConnection()){
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(c,new org.springframework.core.io.FileSystemResource("scripts/telemetry-history-labels-postgresql.sql"));
        }
        assertThat(f.jdbc.queryForObject("SELECT count(*) FROM entity_change_log WHERE record_name IS NOT NULL",Integer.class)).isZero();
        f.sink.acceptFieldChangeDurable(new FieldChangeRecord(java.time.Instant.now(),"UPDATE","Legacy","1","user","trace",1,"[{\"field\":\"name\",\"old\":\"a\",\"new\":\"b\"}]"));
        assertThat(f.jdbc.queryForObject("SELECT record_name FROM entity_change_log WHERE entity='Legacy'",String.class)).isNull();
        assertThat(f.sink.getState().failedBatches()).isZero();
    }
    private static com.fasterxml.jackson.databind.JsonNode field(String payload,String name) throws Exception {
        for(var field:JSON.readTree(payload))if(field.path("field").asText().equals(name))return field;
        throw new AssertionError("Missing field "+name+" in "+payload);
    }
    private static String json(Object value) {return value instanceof byte[] bytes?new String(bytes,java.nio.charset.StandardCharsets.UTF_8):value.toString();}
    @Entity(name="AuditNamed") @Table(name="audit_named") @FieldAudit
    @RlsLabels(code="code",name="name")
    public static class Named {
        @Id @GeneratedValue(strategy=GenerationType.IDENTITY) public Long id;
        public String code;
        @Column(length=1500) public String name;
        @ManyToOne(fetch=FetchType.LAZY) public Named link;
        @ManyToOne(fetch=FetchType.LAZY) public Named secretLink;
        protected Named(){ }
        Named(String code,String name){this.code=code;this.name=name;}
        public String getDisplayName(){throw new AssertionError("Business name getter must not run during flush");}
    }
    @Entity(name="AuditLine") @Table(name="audit_line") @FieldAudit
    @TableSectionMetadata(parentEntity=Named.class,parentField="parent")
    public static class Line {
        @Id @GeneratedValue(strategy=GenerationType.IDENTITY) public Long id;
        @ManyToOne(fetch=FetchType.LAZY) public Named parent;
        @Column(name="row_value") public String value;
        public Line(){ }
    }
    @Entity(name="AuditCaptioned") @Table(name="audit_captioned") @FieldAudit
    public static class Captioned {
        @Id @GeneratedValue(strategy=GenerationType.IDENTITY) public Long id;
        public String code;
        public String title;
        public Captioned(){ }
        public String getDisplayName(){throw new AssertionError("No getters during flush");}
    }
}
