package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.telemetry.model.EntityChangeLogEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.access.AccessDeniedException;
import com.fasterxml.jackson.databind.ObjectMapper;

class FieldAuditStorageIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String OLD="[{\"field\":\"name\",\"old\":\"before\",\"new\":\"after\"},{\"field\":\"Rows\",\"added\":2,\"removed\":1,\"changed\":3}]";
    @Test void h2StorageCompatibility() throws Exception {
        verify("jdbc:h2:mem:storage_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlStorageCompatibility() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password)) {
            // Recreate the pre-06.3 table shape without changing the historical data.
            for(String column:List.of("record_code","record_name","payload_version"))f.jdbc.execute("ALTER TABLE entity_change_log DROP COLUMN "+column);
            insertOldSql(f,"BeforeMigration",OLD);
            var before=f.jdbc.queryForMap("SELECT id,changed_at,payload,field_count FROM entity_change_log");
            String saved=f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class);
            for(int i=0;i<2;i++)try(var connection=f.source.getConnection()){
                ScriptUtils.executeSqlScript(connection,new FileSystemResource("scripts/telemetry-history-storage-postgresql.sql"));
            }
            var migrated=f.jdbc.queryForMap("SELECT * FROM entity_change_log WHERE id=?",before.get("id"));
            assertThat(migrated.get("record_code")).isNull();assertThat(migrated.get("record_name")).isNull();assertThat(migrated.get("payload_version")).isNull();
            assertThat(migrated.get("changed_at")).isEqualTo(before.get("changed_at"));assertThat(migrated.get("field_count")).isEqualTo(before.get("field_count"));
            assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",String.class,before.get("id"))).isEqualTo(saved);
            insertOldSql(f,"OldSqlAfterMigration",OLD); // No DEFAULT may relabel an old writer as version 2.
            var old8=new FieldChangeRecord(Instant.now(),"UPDATE","OldCtor8","1","user",null,2,OLD);
            var old10=new FieldChangeRecord(Instant.now(),"UPDATE","OldCtor10","1","user",null,2,OLD,"C1","Historical label");
            assertThat(old8.payloadVersion()).isNull();assertThat(old10.payloadVersion()).isNull();
            f.sink.acceptFieldChangeDurable(old8);f.sink.acceptFieldChangeDurable(old10);
            var accumulator=new FieldAuditAccumulator("DeletedBusinessRecord","1");accumulator.setType("UPDATE");
            accumulator.label(new FieldAuditLabels.Label("CODE","Saved historical name"),true);
            accumulator.addScalar(new FieldChange("value","before","after"));
            var current=accumulator.toRecord();assertThat(current.payloadVersion()).isEqualTo(FieldChangeRecord.CURRENT_PAYLOAD_VERSION);
            f.sink.acceptFieldChangeDurable(current);
            f.sink.acceptFieldChangeDurable(new FieldChangeRecord(Instant.now(),"UPDATE","FutureFormat","1","user",null,2,OLD,null,null,99));
            // Rich but unversioned data from the intermediate 06.3–06.7 writers remains unversioned.
            insertOldSql(f,"UnversionedRich",current.payload());

            long currentId=f.jdbc.queryForObject("SELECT id FROM entity_change_log WHERE entity='DeletedBusinessRecord'",Long.class);
            f.tx.executeWithoutResult(s->{var entity=f.em.find(EntityChangeLogEntity.class,currentId);
                assertThat(entity.getPayloadVersion()).isEqualTo(2);assertThat(entity.getRecordCode()).isEqualTo("CODE");
                assertThat(entity.getRecordName()).isEqualTo("Saved historical name");
                try {assertThat(JSON.readTree(entity.getPayload())).isEqualTo(JSON.readTree(current.payload()));}catch(Exception failure){throw new AssertionError(failure);}
            });
            // A real listener publication also supplies the version explicitly.
            f.tx.executeWithoutResult(s->{f.mutate("INSERT",null);f.em.flush();});
            assertThat(f.jdbc.queryForObject("SELECT payload_version FROM entity_change_log WHERE entity='SettingValue'",Integer.class)).isEqualTo(2);

            var reader=new FieldAuditQueryService(f.jdbc);var previous=SecurityContextHolder.getContext();
            try {
                var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                SecurityContextHolder.setContext(context);
                var filter=new FieldAuditQueryService.ChangeFilter(null,null,null,null,null,200);
                var rows=reader.queryChanges(filter);assertThat(rows).hasSize(8);
                for(var row:rows) {
                    String payload=reader.payloadById(row.id());assertThat(JSON.readTree(payload).isArray()).isTrue();
                    if(row.entity().equals("DeletedBusinessRecord")){
                        assertThat(row.payloadVersion()).isEqualTo(2);assertThat(row.recordCode()).isEqualTo("CODE");assertThat(row.recordName()).isEqualTo("Saved historical name");
                    } else if(row.entity().equals("FutureFormat"))assertThat(row.payloadVersion()).isEqualTo(99);
                    else if(!row.entity().equals("SettingValue"))assertThat(row.payloadVersion()).isNull();
                    if(row.entity().equals("BeforeMigration"))assertThat(payload).isEqualTo(saved);
                    if(row.entity().equals("UnversionedRich"))assertThat(JSON.readTree(payload)).isEqualTo(JSON.readTree(current.payload()));
                }
                assertThat(rows.stream().filter(row->row.entity().equals("BeforeMigration")).findFirst().orElseThrow().recordName()).isNull();
                assertThat(reader.payloadById(Long.MAX_VALUE)).isNull();
                var legacyRow=new FieldAuditQueryService.ChangeRow(1,Instant.now(),"UPDATE","Old","1","user",null,2);
                assertThat(legacyRow.payloadVersion()).isNull();assertThat(legacyRow.recordName()).isNull();
                context.setAuthentication(new UsernamePasswordAuthenticationToken("user","unused",List.of(new SimpleGrantedAuthority("ROLE_USER"))));
                assertThatThrownBy(()->reader.queryChanges(filter)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->reader.payloadById(currentId)).isInstanceOf(AccessDeniedException.class);
            } finally {SecurityContextHolder.setContext(previous);}
            assertThat(f.sink.getState().failedBatches()).isZero();
            if(url.startsWith("jdbc:postgresql:"))freshPostgresqlDdl(f);
        }
    }
    private static void freshPostgresqlDdl(FieldAuditTransactionsIT.Fixture f) throws Exception {
        String schema="audit_fresh_"+UUID.randomUUID().toString().replace("-","");
        f.jdbc.execute("CREATE SCHEMA "+schema);
        try(var connection=f.source.getConnection()) {
            connection.setSchema(schema);
            for(int i=0;i<2;i++)ScriptUtils.executeSqlScript(connection,new FileSystemResource("scripts/entity-change-log.sql"));
            for(String column:List.of("record_code","record_name","payload_version"))try(var columns=connection.getMetaData().getColumns(null,schema,"entity_change_log",column)){
                assertThat(columns.next()).as(column).isTrue();assertThat(columns.getInt("NULLABLE")).isEqualTo(java.sql.DatabaseMetaData.columnNullable);
                assertThat(columns.getString("COLUMN_DEF")).isNull();
            }
        } finally {f.jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
    }
    private static void insertOldSql(FieldAuditTransactionsIT.Fixture f,String entity,String payload) throws Exception {
        String expression=f.source.getUrl().startsWith("jdbc:postgresql:")?"CAST(? AS jsonb)":"? FORMAT JSON";
        f.jdbc.update("INSERT INTO entity_change_log (changed_at,change_type,entity,entity_id,user_id,trace_id,field_count,payload) VALUES (?,?,?,?,?,?,?,"+expression+")",
                Timestamp.from(Instant.parse("2026-11-30T10:00:00Z")),"UPDATE",entity,"1","legacy",null,JSON.readTree(payload).size(),payload);
    }
}
