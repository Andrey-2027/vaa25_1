package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/** Schema-only preparation: repeatable migration preserves historical data and old writers. */
class FieldAuditSearchSchemaIT {
    @Test void h2SearchSchema() throws Exception {
        verify("jdbc:h2:mem:search_schema_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }

    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlSearchSchema() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password)) {
            // Fresh Hibernate schema and upgrade DDL must agree on index order.
            assertIndex(f);
            f.jdbc.execute("DROP INDEX ix_ecl_time_id");
            var old=new FieldChangeRecord(Instant.parse("2026-12-01T10:00:00Z"),"UPDATE","Legacy","1","user",null,1,
                    "[{\"field\":\"status\",\"old\":\"Черновик\",\"new\":\"Согласован\"}]");
            f.sink.acceptFieldChangeDurable(old);
            var before=f.jdbc.queryForMap("SELECT id,changed_at,payload_version,record_name FROM entity_change_log");
            String payload=f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class);
            for(int i=0;i<2;i++)try(var connection=f.source.getConnection()) {
                ScriptUtils.executeSqlScript(connection,new FileSystemResource("scripts/telemetry-history-search-postgresql.sql"));
            }
            assertIndex(f);
            assertThat(f.jdbc.queryForMap("SELECT id,changed_at,payload_version,record_name FROM entity_change_log")).isEqualTo(before);
            assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log",String.class)).isEqualTo(payload);
            // Old constructor/writer still works after migration, with no manufactured version/label.
            f.sink.acceptFieldChangeDurable(old);
            assertThat(f.count()).isEqualTo(2);
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM entity_change_log WHERE payload_version IS NULL AND record_name IS NULL",Long.class)).isEqualTo(2);
            assertThat(f.sink.getState().failedBatches()).isZero();
        }
    }

    private void assertIndex(FieldAuditTransactionsIT.Fixture f) throws Exception {
        List<String> columns=new ArrayList<>();
        try(var connection=f.source.getConnection();var indexes=connection.getMetaData()
                .getIndexInfo(null,f.schema,"entity_change_log",false,false)) {
            while(indexes.next())if("ix_ecl_time_id".equalsIgnoreCase(indexes.getString("INDEX_NAME")))
                columns.add(indexes.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT));
        }
        assertThat(columns).containsExactly("changed_at","id");
    }
}
