package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.time.Instant;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Action;
import org.ipro.telemetry.api.FieldHistory.Filter;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class FieldHistoryPersistenceIT {
    private static final Instant TIME=Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant FROM=Instant.parse("2026-11-30T21:00:00Z"), TO=Instant.parse("2026-12-01T21:00:00Z");
    @Test void h2HistorySearch() throws Exception {
        verify("jdbc:h2:mem:history_page_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlHistorySearch() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url,String user,String password) throws Exception {
        var previous=SecurityContextHolder.getContext();
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password)) {
            if(url.startsWith("jdbc:h2:"))try(var c=f.source.getConnection()) {
                ScriptUtils.executeSqlScript(c,new FileSystemResource("scripts/telemetry-history-search-h2.sql"));
            }
            var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(context);
            var jdbc=new ProbeJdbc(f.jdbc);FieldHistory service=new FieldAuditQueryService(jdbc);
            var json=new ObjectMapper();var corpus=json.readTree(new java.io.File("platform-telemetry/src/test/resources/history-search-cases.json"));
            String rich=corpus.path("payloads").path("rich").toString();
            long a=save(f,TIME,"UPDATE","Document","1","alice","trace-a","D1","Старое имя",rich);
            long b=save(f,TIME,"INSERT","Document","2","alice2","trace-b",null,null,"[]");
            long c=save(f,TIME,"DELETE","Other","1","bob","trace-c","ЁЖ-100%_!","ΟΣ İ","[]");
            long start=save(f,FROM,"UPDATE","Boundary","start","clock",null,null,null,"[]");
            long end=save(f,TO,"UPDATE","Boundary","end","clock",null,null,null,"[]");
            save(f,FROM.minusSeconds(1),"UPDATE","Boundary","before","clock",null,null,null,"[]");

            var all=service.search(Filter.all(),PageRequest.of(0,20));
            assertThat(all.getTotalElements()).isEqualTo(6);
            assertThat(all.getContent()).extracting(FieldHistory.Row::id).startsWith(end,c,b,a,start);
            var document=filter(null,null,"Document",null,null,Set.of(),null,null,null,null,null,null);
            var extent=service.range("Document","1").orElseThrow();assertThat(extent.first()).isEqualTo(TIME);assertThat(extent.last()).isEqualTo(TIME);assertThat(extent.total()).isEqualTo(1);
            assertThat(service.range("Document","absent")).isEmpty();
            var position=service.locate(document,Sort.unsorted(),b,0).orElseThrow();assertThat(position.index()).isZero();assertThat(position.total()).isEqualTo(2);
            assertThat(service.locate(document,Sort.unsorted(),b,1).orElseThrow().row().id()).isEqualTo(a);
            assertThat(service.locate(document,Sort.unsorted(),a,-1).orElseThrow().row().id()).isEqualTo(b);
            assertThat(service.locate(document,Sort.unsorted(),a,1)).isEmpty();assertThat(service.locate(document,Sort.unsorted(),c,0)).isEmpty();
            assertThat(service.locate(document,Sort.by(Sort.Direction.ASC,"id"),a,1).orElseThrow().row().id()).isEqualTo(b);
            assertThat(service.search(document,new Offset(1,1,Sort.unsorted())).getContent()).extracting(FieldHistory.Row::id).containsExactly(a);
            assertThat(service.search(document,new Offset(100,20,Sort.unsorted())).getTotalElements()).isEqualTo(2);
            assertThat(service.search(document,new Offset(100,20,Sort.unsorted()))).isEmpty();
            for(var direction:Sort.Direction.values())
                assertThat(service.search(document,PageRequest.of(0,20,Sort.by(direction,"recordName"))).getContent())
                        .extracting(FieldHistory.Row::id).containsExactly(a,b);
            assertThat(service.search(document,PageRequest.of(0,20,Sort.by(Sort.Order.asc("entity"),Sort.Order.asc("id")))).getContent())
                    .extracting(FieldHistory.Row::id).containsExactly(a,b);

            expect(service,filter(FROM,TO,null,null,null,Set.of(),null,null,null,null,null,null),4);
            expect(service,filter(null,null,null,"1",null,Set.of(),null,null,null,null,null,null),2);
            expect(service,filter(null,null,"Document",null,"alice",Set.of(),null,null,null,null,null,null),1);
            expect(service,filter(null,null,"document",null,null,Set.of(),null,null,null,null,null,null),0);
            expect(service,filter(null,null,null,null,"ali",Set.of(),null,null,null,null,null,null),0);
            expect(service,filter(null,null,null,null,null,Set.of(Action.INSERT,Action.DELETE),null,null,null,null,null,null),2);
            expect(service,filter(null,null,null,null,null,Set.of(),"ёж",null,null,null,null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),"%_!",null,null,null,null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,"οσ i",null,null,null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"СРОЧНО",null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"старое имя",null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"HIDDEN-NEW",null),0);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,"Items.quantity","999",null,null),0);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,"Items.quantity","2",null,null),1);
            expect(service,filter(null,null,"Document","1","alice",Set.of(Action.UPDATE),"D1","старое","status","Согласован","Срочно","trace-a"),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,"status","Срочно","Старое имя",null),0);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"' OR true --",null),0);

            var details=service.details(a).orElseThrow();
            assertThat(json.readTree(details.payload())).isEqualTo(json.readTree(rich));
            jdbc.reset();
            var parsed=org.ipro.telemetry.api.FieldHistoryDetailsReader.read(details);
            assertThat(parsed.state()).isEqualTo(FieldHistory.SummaryState.READABLE);
            assertThat(parsed.fields()).isNotEmpty();assertThat(parsed.sections()).isNotEmpty();
            assertThat(parsed.toString()).doesNotContain("HIDDEN-OLD","HIDDEN-NEW","HIDDEN-REF","HIDDEN-FUTURE");
            assertThat(jdbc.counts.get()).isZero();assertThat(jdbc.selects.get()).isZero();
            assertThat(json.readTree(details.payload())).isEqualTo(json.readTree(rich));
            assertThat(details.row().payloadAvailable()).isTrue();assertThat(details.row().historicalNameAvailable()).isTrue();
            assertThat(service.details(b).orElseThrow().row().historicalNameAvailable()).isFalse();
            assertThat(service.details(Long.MAX_VALUE)).isEmpty();
            var oldService=(FieldAuditQueryService)service;
            assertThat(oldService.queryChanges(new FieldAuditQueryService.ChangeFilter("Document",null,"ali",null,null,500))).hasSize(2);

            jdbc.reset();assertThat(service.count(document)).isEqualTo(2);
            assertThat(jdbc.counts.get()).isEqualTo(1);assertThat(jdbc.selects.get()).isZero();
            jdbc.reset();service.search(document,PageRequest.of(0,20));
            assertThat(jdbc.counts.get()).isEqualTo(1);assertThat(jdbc.selects.get()).isEqualTo(1);
            assertThat(jdbc.lastSelect).doesNotContain(", payload FROM");

            jdbc.reset();assertThat(service.fetch(document,PageRequest.of(0,20))).hasSize(2);
            assertThat(jdbc.counts.get()).isZero();assertThat(jdbc.selects.get()).isEqualTo(1);
            jdbc.reset();assertThat(service.options(FieldHistory.Option.ENTITY,"label-match",java.util.Set.of("Document"),0,20)).contains("Document");
            assertThat(jdbc.counts.get()).isZero();assertThat(jdbc.selects.get()).isEqualTo(1);
            assertThat(service.options(FieldHistory.Option.ENTITY,"no-match",java.util.Set.of(),0,20)).isEmpty();

            metadataConditions(service);
            beyond2000(f,service);
            snapshot(f,jdbc,service);
            malformed(f,service);
            readPolicyRestoresConnection(f);
            pooledReadLeavesCleanConnection(f,url,user,password);
            assertThat(f.sink.getState().failedBatches()).isZero();
            System.out.printf("FIELD_HISTORY_SEARCH product=%s bulk=2105 snapshots=verified%n",url.startsWith("jdbc:h2:")?"H2":"PostgreSQL");
        } finally {SecurityContextHolder.setContext(previous);}
    }

    private void metadataConditions(FieldHistory service){
        var document=filter(null,null,"Document",null,null,Set.of(),null,null,null,null,null,null);
        for(var mode:List.of(FieldHistory.Comparison.CONTAINS,FieldHistory.Comparison.EQ,FieldHistory.Comparison.STARTS_WITH,FieldHistory.Comparison.ENDS_WITH)){
            String value=mode==FieldHistory.Comparison.EQ?"СТАРОЕ ИМЯ":mode==FieldHistory.Comparison.ENDS_WITH?"имя":"старое";
            var expression=new FieldHistory.Condition(FieldHistory.MetadataField.RECORD,mode,List.of(value));
            var selected=withExpression(document,expression);
            assertThat(service.count(selected)).isEqualTo(1);assertThat(service.fetch(selected,PageRequest.of(0,20))).hasSize(1);
            assertThat(service.search(selected,PageRequest.of(0,20)).getTotalElements()).isEqualTo(1);
        }
        for(var mode:List.of(FieldHistory.Comparison.NE,FieldHistory.Comparison.NOT_CONTAINS))
            assertThat(service.count(withExpression(document,new FieldHistory.Condition(FieldHistory.MetadataField.RECORD,mode,List.of("Старое имя"))))).isZero();
        assertThat(service.count(withExpression(document,new FieldHistory.Condition(FieldHistory.MetadataField.RECORD,FieldHistory.Comparison.IS_NULL,List.of())))).isEqualTo(1);
        assertThat(service.count(withExpression(FieldHistory.Filter.all(),new FieldHistory.Condition(FieldHistory.MetadataField.RECORD_CODE,FieldHistory.Comparison.EQ,List.of("ёж-100%_!"))))).isEqualTo(1);
        assertThat(service.count(withExpression(FieldHistory.Filter.all(),new FieldHistory.Condition(FieldHistory.MetadataField.RECORD,FieldHistory.Comparison.CONTAINS,List.of("%' OR 1=1 --"))))).isZero();
        var either=new FieldHistory.Group(true,List.of(new FieldHistory.Condition(FieldHistory.MetadataField.RECORD_CODE,FieldHistory.Comparison.EQ,List.of("D1")),
            new FieldHistory.Condition(FieldHistory.MetadataField.ACTION,FieldHistory.Comparison.IN,List.of("DELETE"))));
        assertThat(service.count(withExpression(FieldHistory.Filter.all(),either))).isEqualTo(2);
        var date=new FieldHistory.Group(false,List.of(new FieldHistory.Condition(FieldHistory.MetadataField.CHANGED_AT,FieldHistory.Comparison.GE,List.of(TIME.toString())),
            new FieldHistory.Condition(FieldHistory.MetadataField.CHANGED_AT,FieldHistory.Comparison.LT,List.of(TIME.plusSeconds(1).toString()))));
        assertThat(service.count(withExpression(document,date))).isEqualTo(2);
    }
    private static FieldHistory.Filter withExpression(FieldHistory.Filter f,FieldHistory.Expression expression){
        return new FieldHistory.Filter(f.from(),f.to(),f.entity(),f.entityId(),f.userId(),f.actions(),f.recordCode(),f.recordName(),f.fieldPath(),f.valueText(),f.quickText(),f.traceId(),expression);
    }

    private void beyond2000(FieldAuditTransactionsIT.Fixture f,FieldHistory service) {
        var batch=new ArrayList<Object[]>();
        for(int i=0;i<2105;i++)batch.add(new Object[]{Timestamp.from(TIME),"Bulk",Integer.toString(i),
                i==0?"Искомое старое имя":null,i==0?"[{\"field\":\"target\",\"old\":\"before-needle\",\"new\":\"after-needle\"}]":"[]"});
        String expression=f.source.getUrl().startsWith("jdbc:h2:")?"? FORMAT JSON":"CAST(? AS jsonb)";
        f.jdbc.batchUpdate("INSERT INTO entity_change_log(changed_at,change_type,entity,entity_id,record_name,field_count,payload) VALUES(?,'UPDATE',?,?,?,1,"+expression+")",batch);
        var bulk=filter(null,null,"Bulk",null,null,Set.of(),null,null,null,null,null,null);
        var page=service.search(bulk,new Offset(2000,5,Sort.unsorted()));assertThat(page.getTotalElements()).isEqualTo(2105);assertThat(page).hasSize(5);
        expect(service,filter(null,null,"Bulk",null,null,Set.of(),null,null,"target","before-needle",null,null),1);
        expect(service,filter(null,null,"Bulk",null,null,Set.of(),null,null,null,null,"after-needle",null),1);
        var result=service.search(filter(null,null,"Bulk",null,null,Set.of(),null,"искомое",null,null,null,null),PageRequest.of(0,20));
        assertThat(result.getContent()).extracting(FieldHistory.Row::entityId).containsExactly("0");
    }

    private void snapshot(FieldAuditTransactionsIT.Fixture f,ProbeJdbc jdbc,FieldHistory service) {
        save(f,TIME,"UPDATE","Snapshot","first","user",null,null,null,"[]");
        var filter=filter(null,null,"Snapshot",null,null,Set.of(),null,null,null,null,null,null);
        jdbc.afterCount=()->{
            try {CompletableFuture.runAsync(()->save(f,TIME,"UPDATE","Snapshot","second","user",null,null,null,"[]")).get(10,TimeUnit.SECONDS);}
            catch(Exception failure){throw new AssertionError("Concurrent publication failed",failure);}
        };
        var page=service.search(filter,PageRequest.of(0,20));
        assertThat(page.getTotalElements()).isEqualTo(1);assertThat(page.getContent()).extracting(FieldHistory.Row::entityId).containsExactly("first");
        assertThat(service.count(filter)).isEqualTo(2);
    }

    private void malformed(FieldAuditTransactionsIT.Fixture f,FieldHistory service) {
        long id=save(f,TIME,"UPDATE","Malformed","1","user",null,null,"Метаданные доступны","{}");
        var metadata=filter(null,null,"Malformed",null,null,Set.of(),null,null,null,null,null,null);
        assertThat(service.count(metadata)).isEqualTo(1);
        expect(service,filter(null,null,"Malformed",null,null,Set.of(),null,null,null,null,"метаданные",null),1);
        assertThat(service.details(id).orElseThrow().payload()).isEqualTo("{}");
        assertThatThrownBy(()->service.count(filter(null,null,"Malformed",null,null,Set.of(),null,null,null,"missing",null,null)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(service.count(metadata)).isEqualTo(1);
    }

    private void readPolicyRestoresConnection(FieldAuditTransactionsIT.Fixture f) throws Exception {
        try(var connection=f.source.getConnection()) {
            var policy=TelemetrySqlDialect.detect(connection).requireHistoryReadPolicy();
            int defaultIsolation=connection.getTransactionIsolation();
            var single=new SingleConnectionDataSource(connection,true);
            var jdbc=new JdbcTemplate(single);
            assertThatThrownBy(()->policy.template(single).execute(status->{
                jdbc.execute((ConnectionCallback<Void>)c->{
                    assertThat(c.getAutoCommit()).isFalse();
                    // H2 accepts setReadOnly but its JDBC connection reports false; PostgreSQL enforces it.
                    if(policy.name().startsWith("PostgreSQL"))assertThat(c.isReadOnly()).isTrue();
                    assertThat(c.getTransactionIsolation()).isEqualTo(policy.isolationLevel());
                    return null;
                });
                throw new IllegalStateException("expected rollback");
            })).isInstanceOf(IllegalStateException.class).hasMessage("expected rollback");
            assertThat(connection.getAutoCommit()).isTrue();
            assertThat(connection.isReadOnly()).isFalse();
            assertThat(connection.getTransactionIsolation()).isEqualTo(defaultIsolation);
            assertThat(jdbc.queryForObject("SELECT 1",Integer.class)).isEqualTo(1);
        }
    }

    private void pooledReadLeavesCleanConnection(FieldAuditTransactionsIT.Fixture f,String url,String user,String password) throws Exception {
        var config=new HikariConfig();
        config.setJdbcUrl(url);config.setUsername(user);config.setPassword(password);config.setSchema(f.schema);
        config.setMaximumPoolSize(1);config.setMinimumIdle(0);config.setAutoCommit(true);
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        try(var pool=new HikariDataSource(config)) {
            var service=new FieldAuditQueryService(new JdbcTemplate(pool));
            assertThat(service.count(Filter.all())).isPositive();
            assertClean(pool);
            var malformed=filter(null,null,"Malformed",null,null,Set.of(),null,null,"missing",null,null,null);
            assertThatThrownBy(()->service.count(malformed)).isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertClean(pool);
        }
    }

    private static void assertClean(HikariDataSource pool) throws Exception {
        try(var connection=pool.getConnection()) {
            assertThat(connection.getAutoCommit()).isTrue();
            assertThat(connection.isReadOnly()).isFalse();
            assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
            try(var statement=connection.createStatement();var result=statement.executeQuery("SELECT 1")) {
                assertThat(result.next()).isTrue();
            }
        }
    }

    private static void expect(FieldHistory service,Filter filter,long expected) {
        var page=service.search(filter,PageRequest.of(0,20));
        assertThat(page.getTotalElements()).as(filter.toString()).isEqualTo(expected);
        assertThat(service.count(filter)).isEqualTo(expected);
        assertThat(page.getContent()).hasSize((int)Math.min(20,expected));
    }
    private static Filter filter(Instant from,Instant to,String entity,String id,String user,Set<Action> actions,
                                 String code,String name,String field,String value,String quick,String trace) {
        return new Filter(from,to,entity,id,user,actions,code,name,field,value,quick,trace);
    }
    private static long save(FieldAuditTransactionsIT.Fixture f,Instant time,String type,String entity,String id,
                             String user,String trace,String code,String name,String payload) {
        f.sink.acceptFieldChangeDurable(new FieldChangeRecord(time,type,entity,id,user,trace,1,payload,code,name,null));
        return f.jdbc.queryForObject("SELECT MAX(id) FROM entity_change_log",Long.class);
    }

    private static final class ProbeJdbc extends JdbcTemplate {
        final AtomicInteger counts=new AtomicInteger(),selects=new AtomicInteger();String lastSelect;Runnable afterCount;
        ProbeJdbc(JdbcTemplate source){super(source.getDataSource());}
        void reset(){counts.set(0);selects.set(0);lastSelect=null;}
        @Override public <T> T queryForObject(String sql,Class<T> type,Object...args) {
            counts.incrementAndGet();T result=super.queryForObject(sql,type,args);
            Runnable hook=afterCount;afterCount=null;if(hook!=null)hook.run();return result;
        }
        @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object...args) {
            selects.incrementAndGet();lastSelect=sql;return super.query(sql,mapper,args);
        }
    }
    private record Offset(long offset,int size,Sort sort) implements Pageable {
        public int getPageNumber(){return Math.toIntExact(offset/size);}public int getPageSize(){return size;}public long getOffset(){return offset;}
        public Sort getSort(){return sort;}public Pageable next(){return new Offset(offset+size,size,sort);}
        public Pageable previousOrFirst(){return new Offset(Math.max(0,offset-size),size,sort);}public Pageable first(){return new Offset(0,size,sort);}
        public Pageable withPage(int page){return new Offset((long)page*size,size,sort);}public boolean hasPrevious(){return offset>0;}
    }
}
