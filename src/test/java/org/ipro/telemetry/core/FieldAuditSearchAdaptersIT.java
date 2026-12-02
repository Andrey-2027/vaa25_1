package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/** Execute one semantic corpus through actual PostgreSQL JSONB and the H2 server callback. */
class FieldAuditSearchAdaptersIT {
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));

    @Test void h2Adapter() throws Exception {
        verify("jdbc:h2:mem:search_adapter_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlAdapter() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url,String user,String password) throws Exception {
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password)) {
            FieldAuditSearchSql adapter;
            try(var connection=f.source.getConnection()){adapter=TelemetrySqlDialect.detect(connection).requireHistorySearch();}
            var corpus=JSON.readTree(Path.of("platform-telemetry/src/test/resources/history-search-cases.json").toFile());
            var sources=corpus.path("payloads").fields();
            while(sources.hasNext()) {
                var source=sources.next();
                f.sink.acceptFieldChangeDurable(new FieldChangeRecord(Instant.now(),"UPDATE",source.getKey(),"1","user",null,1,
                        JSON.writeValueAsString(source.getValue())));
            }
            assertThat(f.sink.getState().failedBatches()).isZero();
            if(url.startsWith("jdbc:h2:")) {
                assertThatThrownBy(()->count(f.jdbc,adapter,"rich","status",null,null)).isInstanceOf(org.springframework.dao.DataAccessException.class)
                        .hasMessageContaining("IPRO_HISTORY_MATCH");
                for(int i=0;i<2;i++)try(var connection=f.source.getConnection()) {
                    ScriptUtils.executeSqlScript(connection,new FileSystemResource("scripts/telemetry-history-search-h2.sql"));
                }
                restrictedH2Reader(f,adapter);
            }
            int cases=0;
            for(JsonNode c:corpus.path("cases")) {
                long actual=count(f.jdbc,adapter,c.path("source").asText(),text(c,"field"),text(c,"value"),text(c,"quick"));
                assertThat(actual).as(c.toString()).isEqualTo(c.path("expected").asBoolean()?1:0);
                cases++;
            }
            System.out.printf("HISTORY_SEARCH_ADAPTER product=%s cases=%d%n",url.startsWith("jdbc:h2:")?"H2":"PostgreSQL",cases);
            // The EXISTS predicate is applied before both count and pagination; rows do not duplicate events.
            var bound=adapter.fieldValue("l","Items.quantity","2");
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM entity_change_log l WHERE "+bound.sql(),Long.class,bound.arguments().toArray())).isEqualTo(1);
            var pageArgs=new ArrayList<>(bound.arguments());pageArgs.add(1);pageArgs.add(10);
            assertThat(f.jdbc.queryForList("SELECT l.id FROM entity_change_log l WHERE "+bound.sql()
                    +" ORDER BY l.id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",pageArgs.toArray())).isEmpty();
            assertThat(count(f.jdbc,adapter,"rich","status","Черновик","Срочно")).isEqualTo(1);
            // Legacy and intermediate writers did not populate labels or payload_version.
            // Search reads the saved shape without upgrading it or inventing a historical name.
            var beforeLegacy=f.jdbc.queryForMap("SELECT id,changed_at,payload_version,record_code,record_name FROM entity_change_log WHERE entity='unversionedRows'");
            String savedLegacy=f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity='unversionedRows'",String.class);
            assertThat(beforeLegacy.get("payload_version")).isNull();assertThat(beforeLegacy.get("record_name")).isNull();
            assertThat(count(f.jdbc,adapter,"unversionedRows","LegacyRows.quantity","9",null)).isEqualTo(1);
            assertThat(f.jdbc.queryForMap("SELECT id,changed_at,payload_version,record_code,record_name FROM entity_change_log WHERE entity='unversionedRows'"))
                    .isEqualTo(beforeLegacy);
            assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity='unversionedRows'",String.class)).isEqualTo(savedLegacy);
            // Unreadable roots must fail rather than advertise a false absence of matches.
            f.jdbc.update("UPDATE entity_change_log SET payload="+(url.startsWith("jdbc:h2:")?"? FORMAT JSON":"CAST(? AS jsonb)")+" WHERE entity='empty'","{}");
            assertThatThrownBy(()->count(f.jdbc,adapter,"empty","status",null,null)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
    }

    private void restrictedH2Reader(FieldAuditTransactionsIT.Fixture f,FieldAuditSearchSql adapter) throws Exception {
        // Installation requires an administrator; querying does not. No runtime CREATE ALIAS fallback.
        f.jdbc.execute("CREATE USER history_reader PASSWORD 'local-reader-test'");
        f.jdbc.execute("GRANT SELECT ON entity_change_log TO history_reader");
        var source=new DriverManagerDataSource(f.source.getUrl().split(";",2)[0],"history_reader","local-reader-test");source.setSchema(f.schema);
        var reader=new JdbcTemplate(source);
        assertThat(count(reader,adapter,"rich","status","Черновик",null)).isEqualTo(1);
        assertThatThrownBy(()->reader.execute("CREATE ALIAS FORBIDDEN_HISTORY FOR 'java.lang.Math.abs(int)'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("Admin");
    }

    private long count(JdbcTemplate jdbc,FieldAuditSearchSql adapter,String source,String field,String value,String quick) {
        var bound=adapter.predicate("l",field,value,quick);
        var args=new ArrayList<Object>();args.add(source);args.addAll(bound.arguments());
        return jdbc.queryForObject("SELECT count(*) FROM entity_change_log l WHERE l.entity=? AND "+bound.sql(),Long.class,args.toArray());
    }
    private static String text(JsonNode c,String field){return c.path(field).isTextual()?c.path(field).textValue():null;}
}
