package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.SummaryState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** Proves the query budget against both supported products, with no business tables present. */
class FieldHistorySummariesPersistenceIT {
    @Test void h2BatchSummaries() {
        verify("jdbc:h2:mem:summary_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlBatchSummaries() {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url,String user,String password) {
        var previous=SecurityContextHolder.getContext();
        var source=new DriverManagerDataSource(url,user,password);var root=new JdbcTemplate(source);
        String schema="summary_"+UUID.randomUUID().toString().replace("-","");root.execute("CREATE SCHEMA "+schema);source.setSchema(schema);
        var jdbc=new ProbeJdbc(source);
        try {
            jdbc.execute("CREATE TABLE entity_change_log(id bigint PRIMARY KEY,changed_at timestamp with time zone NOT NULL,"
                    +"change_type varchar(10),entity varchar(200),entity_id varchar(100),user_id varchar(100),trace_id varchar(40),"
                    +"field_count int,record_code varchar(200),record_name varchar(500),payload_version int,operation_id varchar(64),instance_id varchar(256),run_id varchar(256),payload "
                    +(url.startsWith("jdbc:h2:")?"JSON":"JSONB")+")");
            var args=new ArrayList<Object[]>();
            for(int i=1;i<=200;i++)args.add(new Object[]{(long)i,"""
                [{"field":"status","old":"secret","new":"***"},
                 {"field":"PrdSpecMtr","added":1,"removed":0,"changed":2,"rows":[{"id":"private-id","name":"private-name"}]},
                 {"field":"PrdSpecOper","added":0,"removed":0,"changed":1,"rows":[]}]
                """});
            jdbc.batchUpdate("INSERT INTO entity_change_log(id,changed_at,entity,entity_id,record_name,payload) VALUES(?,CURRENT_TIMESTAMP,'DeletedDocument','gone','Старое имя',"
                    +(url.startsWith("jdbc:h2:")?"? FORMAT JSON":"CAST(? AS jsonb)")+")",args);
            var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(context);
            FieldHistory service=new FieldAuditQueryService(jdbc);
            for(int size:new int[]{1,50,200}) {
                jdbc.sql.clear();
                var page=service.search(FieldHistory.Filter.all(),PageRequest.of(0,size));
                var ids=page.map(FieldHistory.Row::id).toList();
                var summaries=service.summaries(ids);
                assertThat(jdbc.sql).hasSize(3);
                assertThat(jdbc.sql.get(0)).startsWith("SELECT COUNT(*)");
                assertThat(jdbc.sql.get(1)).doesNotContain(", payload FROM");
                assertThat(jdbc.sql.get(2)).startsWith("SELECT id,payload_version,payload FROM entity_change_log WHERE id IN (");
                assertThat(summaries).hasSize(size);
                assertThat(new ArrayList<>(summaries.keySet())).isEqualTo(ids);
                assertThat(page.getContent()).allSatisfy(row->assertThat(row.recordName()).isEqualTo("Старое имя"));
                assertThat(summaries.values()).allSatisfy(s->{
                    assertThat(s.state()).isEqualTo(SummaryState.READABLE);
                    assertThat(s.fields()).containsExactly("status","PrdSpecMtr","PrdSpecOper");
                    assertThat(s.sections()).extracting(FieldHistory.SectionSummary::path).containsExactly("PrdSpecMtr","PrdSpecOper");
                    assertThat(s.sections().get(0).rows().changed()).isEqualTo(2);
                    assertThat(s.sections().get(1).rows().changed()).isEqualTo(1);
                    assertThat(s.rows().changed()).isEqualTo(3);
                    assertThat(s.toString()).doesNotContain("secret","***","private");
                });
                assertThatThrownBy(()->summaries.clear()).isInstanceOf(UnsupportedOperationException.class);
            }
            // Deletion between search and batch must not silently become "no changes".
            jdbc.update("DELETE FROM entity_change_log WHERE id=1");
            jdbc.update("UPDATE entity_change_log SET payload=NULL WHERE id=2");
            String json=url.startsWith("jdbc:h2:")?"'{}' FORMAT JSON":"CAST('{}' AS jsonb)";
            jdbc.update("UPDATE entity_change_log SET payload="+json+" WHERE id=3");
            jdbc.update("UPDATE entity_change_log SET payload_version=999 WHERE id=4");
            jdbc.sql.clear();
            var mixed=service.summaries(List.of(5L,4L,3L,2L,1L));
            assertThat(jdbc.sql).hasSize(1);
            assertThat(mixed.values()).extracting(FieldHistory.Summary::state).containsExactly(SummaryState.READABLE,
                    SummaryState.UNSUPPORTED_VERSION,SummaryState.UNREADABLE,SummaryState.ABSENT,SummaryState.MISSING);
            jdbc.sql.clear();assertThat(service.summaries(List.of())).isEmpty();assertThat(jdbc.sql).isEmpty();
            assertThatThrownBy(()->service.summaries(LongStream.rangeClosed(1,201).boxed().toList())).isInstanceOf(IllegalArgumentException.class);
            assertThat(jdbc.sql).isEmpty();
            jdbc.execute("DROP TABLE entity_change_log");
            assertThatThrownBy(()->service.summaries(List.of(5L))).isInstanceOf(org.springframework.dao.DataAccessException.class);
            System.out.printf("HISTORY_SUMMARIES product=%s sizes=1,50,200 pagePlusBatchSelects=3 batchSelects=1 businessTables=0%n",url.startsWith("jdbc:h2:")?"H2":"PostgreSQL");
        } finally {
            try {jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
            finally {SecurityContextHolder.setContext(previous);}
        }
    }

    private static final class ProbeJdbc extends JdbcTemplate {
        final List<String> sql=new ArrayList<>();
        ProbeJdbc(DriverManagerDataSource source){super(source);}
        @Override public <T> List<T> query(String query,RowMapper<T> mapper,Object... args) {
            sql.add(query);return super.query(query,mapper,args);
        }
        @Override public <T> T queryForObject(String query,Class<T> type,Object... args) {
            sql.add(query);return super.queryForObject(query,type,args);
        }
    }
}
