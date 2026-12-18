package org.ipro.telemetry.model;

import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.OperationJournal.Filter;
import org.ipro.telemetry.api.OperationJournal.Key;
import org.ipro.telemetry.api.OperationJournal.Mode;
import org.ipro.telemetry.api.OperationJournal.Outcome;
import org.ipro.telemetry.core.OperationJournalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;

class OperationJournalPersistenceIT {
    private JdbcTemplate root,jdbc;
    private String schema;
    private OperationJournal service;
    private final Instant now=Instant.parse("2026-11-29T10:00:00Z");
    @BeforeEach void setup(){
        String url=System.getenv("DIAGNOSTICS_TEST_DATABASE_URL");
        if(url==null)url="jdbc:h2:mem:journal_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
        String user=System.getenv().getOrDefault("DIAGNOSTICS_TEST_DATABASE_USER","sa");
        String password=System.getenv().getOrDefault("DIAGNOSTICS_TEST_DATABASE_PASSWORD","");
        schema="journal_"+UUID.randomUUID().toString().replace("-","");
        root=new JdbcTemplate(new DriverManagerDataSource(url,user,password));root.execute("CREATE SCHEMA "+schema);
        var source=new DriverManagerDataSource(url,user,password);source.setSchema(schema);jdbc=new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE operation_log(id bigint PRIMARY KEY,event_type varchar(32),level varchar(16),
                  started_at timestamp with time zone,duration_ms double precision,trace_id varchar(64),user_id varchar(64),
                  operation varchar(255),entity varchar(255),entity_id varchar(64),sql_count integer,sql_total_ms double precision,
                  n1 boolean,error_message text,diagnostic_code varchar(36),occurrence_id varchar(64),build varchar(256),
                  operation_id varchar(64),instance_id varchar(256),run_id varchar(256),session_id varchar(64),payload text)
                """);
        service=new OperationJournalService(jdbc);
        var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("admin",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context);
    }
    @AfterEach void cleanup(){SecurityContextHolder.clearContext();if(root!=null)root.execute("DROP SCHEMA "+schema+" CASCADE");}
    private Filter all(){return filter(null,null,null,null,null,null,null,false,null);}
    @Test void exactScopeSeparatesLoginsPrefixesCasesAndOriginsAndSurvivesLegacyConstructor() {
        insert(1,"one","ACTION","INFO","r","trace"); insert(2,"two","ACTION","INFO","r","trace");
        insert(3,"three","ACTION","INFO","other","trace"); insert(4,"four","ACTION","INFO","r","trace");
        insert(5,"five","ACTION","INFO","r","trace");
        jdbc.update("UPDATE operation_log SET session_id='s-one'");
        jdbc.update("UPDATE operation_log SET session_id='s-two' WHERE id=2");
        jdbc.update("UPDATE operation_log SET user_id='alice-extra' WHERE id=4");
        jdbc.update("UPDATE operation_log SET user_id='ALICE' WHERE id=5");
        var scope = new OperationJournal.Scope("alice","s-one","instance","r",null);
        var base=all();
        var exact=new Filter(null,null,Mode.ALL,null,null,null,null,null,null,null,false,null,null,scope);
        assertThat(service.search(exact,PageRequest.of(0,50)).getContent()).extracting(OperationJournal.Row::primaryEventId).containsExactly(1L);
        var user=new Filter(null,null,Mode.ALL,null,null,null,null,null,null,null,false,null,null,new OperationJournal.Scope("alice",null,null,null,null));
        assertThat(service.search(user,PageRequest.of(0,50)).getTotalElements()).isEqualTo(3);
        var op=new Filter(null,null,Mode.ALL,null,null,null,null,null,null,null,false,null,null,new OperationJournal.Scope(null,null,"instance","r","two"));
        assertThat(service.search(op,PageRequest.of(0,50)).getContent()).extracting(OperationJournal.Row::primaryEventId).containsExactly(2L);
        assertThat(base.scope()).isNull(); assertThat(service.search(base,PageRequest.of(0,50)).getTotalElements()).isEqualTo(5);
        assertThatThrownBy(() -> new OperationJournal.Scope(null,null,null,null,null)).isInstanceOf(IllegalArgumentException.class);
    }
    private Filter filter(Instant from,Instant to,String text,String category,String user,Outcome outcome,Long duration,boolean n1,String exact){
        return new Filter(from,to,Mode.ALL,text,category,user,null,null,outcome,duration,n1,exact,null);
    }
    private void insert(long id,String op,String type,String level,String run,String trace){
        jdbc.update("""
                INSERT INTO operation_log(id,operation_id,event_type,level,instance_id,run_id,trace_id,started_at,
                    duration_ms,sql_count,sql_total_ms,n1,user_id,operation,entity,payload)
                VALUES(?,?,?,?,?,?,?,?,100,4,20,false,'alice','save:Document','Document',?)
                """,id,op,type,level,"instance",run,trace,Timestamp.from(now),type.equals("TRACE")?"{\"name\":\"trace\"}":"{\"name\":\"action\"}");
    }
    @Test void groupsByOperationAndOriginNeverTraceAndKeepsHistoricalEvents(){
        insert(1,"one","ACTION","INFO","r","shared");insert(2,"one","TRACE","INFO","r","shared");
        insert(3,"one","ERROR","ERROR","r","shared");insert(4,"two","ACTION","INFO","r","shared");
        insert(5,null,"TRACE","INFO","r","shared");insert(6,null,"ERROR","ERROR","r","shared");
        insert(7,"one","ACTION","INFO","other-run","shared");
        var page=service.search(all(),PageRequest.of(0,50,Sort.by("id")));
        assertThat(page.getTotalElements()).isEqualTo(5);
        var one=page.getContent().getFirst();assertThat(one.eventCount()).isEqualTo(3);
        assertThat(one.primaryEventId()).isEqualTo(1);assertThat(one.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(one.durationMs()).isEqualTo(100);assertThat(one.sqlCount()).isEqualTo(4);assertThat(one.sqlTotalMs()).isEqualTo(20);
        var detail=service.details(one.key(),PageRequest.of(0,2)).orElseThrow();
        assertThat(detail.payloadEventId()).isEqualTo(2);assertThat(detail.payload()).isEqualTo("{\"name\":\"trace\"}");
        assertThat(detail.events().getTotalElements()).isEqualTo(3);assertThat(detail.events().getContent()).extracting(OperationJournal.Event::id).containsExactly(1L,2L);
        assertThat(service.details(one.key(),PageRequest.of(1,2)).orElseThrow().events().getContent()).extracting(OperationJournal.Event::id).containsExactly(3L);
        assertThat(page.getContent().stream().filter(r->r.key().eventId()!=null)).hasSize(2);
        assertThat(service.details(new Key("missing","instance","r",null),PageRequest.of(0,50))).isEmpty();
    }
    @Test void relatedMatchesSelectWholeGroupIncludingEvidenceOutsidePeriod(){
        insert(1,"one","ACTION","INFO","r","trace");insert(2,"one","ERROR","ERROR","r","trace");
        jdbc.update("UPDATE operation_log SET started_at=?,diagnostic_code='code',user_id='bob',error_message='quoted %_!' WHERE id=2",Timestamp.from(now.plusSeconds(1)));
        var f=filter(now.plusSeconds(1),now.plusSeconds(2),"%_!","ERROR","bob",Outcome.ERROR,100L,false,"code");
        var page=service.search(f,PageRequest.of(0,50));
        assertThat(page.getTotalElements()).isEqualTo(1);var row=page.getContent().getFirst();
        assertThat(row.matchedEventId()).isEqualTo(2);assertThat(row.primaryEventId()).isEqualTo(1);assertThat(row.eventCount()).isEqualTo(2);
        assertThat(service.search(filter(now.plusSeconds(2),null,null,null,null,null,null,false,null),PageRequest.of(0,50))).isEmpty();
        assertThat(service.search(filter(null,null,null,"ACTION","bob",null,null,false,null),PageRequest.of(0,50))).isEmpty();
    }
    @Test void groupsBeforePaginationStableTiesAndFindsExactIdentifiersBeyond500(){
        var args=new java.util.ArrayList<Object[]>();
        for(int i=1;i<=610;i++)args.add(new Object[]{(long)i,"op-"+i,Timestamp.from(now)});
        jdbc.batchUpdate("INSERT INTO operation_log(id,operation_id,started_at,event_type,level,n1) VALUES(?,?,?,'ACTION','INFO',false)",args);
        jdbc.update("UPDATE operation_log SET trace_id='target-trace',diagnostic_code='target-code',occurrence_id='target-case' WHERE id=1");
        insert(700,"op-1","TRACE","INFO",null,"target-trace");jdbc.update("UPDATE operation_log SET instance_id=null WHERE id=700");
        var page=service.search(all(),PageRequest.of(0,50));assertThat(page.getTotalElements()).isEqualTo(610);
        assertThat(page.getContent()).hasSize(50);assertThat(page.getContent().getFirst().primaryEventId()).isEqualTo(610);
        assertThat(service.search(all(),PageRequest.of(1,50)).getContent()).doesNotContainAnyElementsOf(page.getContent());
        for(String id:List.of("op-1","target-trace","target-code","target-case")){
            var match=service.search(filter(null,null,null,null,null,null,null,false,id),PageRequest.of(0,50));
            assertThat(match.getTotalElements()).isEqualTo(1);assertThat(match.getContent().getFirst().eventCount()).isEqualTo(2);
        }
    }
    @Test void locateReturnsTheStablePositionBeyond500WithTheSameFiltersAndSort(){
        var args=new java.util.ArrayList<Object[]>();for(int i=1;i<=610;i++)args.add(new Object[]{(long)i,"op-"+i,Timestamp.from(now)});
        jdbc.batchUpdate("INSERT INTO operation_log(id,operation_id,started_at,event_type,level,n1) VALUES(?,?,?,'ACTION','INFO',false)",args);
        var key=new Key("op-1",null,null,null);
        var position=service.locate(all(),Sort.unsorted(),key).orElseThrow();
        assertThat(position.index()).isEqualTo(609);assertThat(position.total()).isEqualTo(610);assertThat(position.row().key()).isEqualTo(key);
        assertThat(service.locate(all(),Sort.by("id"),key).orElseThrow().index()).isZero();
        assertThat(service.locate(filter(now.plusSeconds(1),null,null,null,null,null,null,false,null),Sort.unsorted(),key)).isEmpty();
        jdbc.update("DELETE FROM operation_log WHERE id=1");assertThat(service.locate(all(),Sort.unsorted(),key)).isEmpty();
        assertThatThrownBy(()->service.locate(all(),Sort.by("invalid"),key)).isInstanceOf(IllegalArgumentException.class);
        SecurityContextHolder.clearContext();assertThatThrownBy(()->service.locate(all(),Sort.unsorted(),key)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }
    @Test void exactSearchSeparatesOperationsOnTheSameTraceAndExpandsOnlyWhenRequested(){
        insert(1,"old","ACTION","INFO","r","shared-trace");insert(2,"recent","ACTION","INFO","r","shared-trace");
        jdbc.update("UPDATE operation_log SET started_at=?,diagnostic_code='old-code' WHERE id=1",Timestamp.from(now.minusSeconds(86400*90)));
        assertThat(service.search(filter(now.minusSeconds(1),now.plusSeconds(1),null,null,null,null,null,false,"old-code"),PageRequest.of(0,50))).isEmpty();
        assertThat(service.search(filter(null,null,null,null,null,null,null,false,"old-code"),PageRequest.of(0,50))).hasSize(1);
        assertThat(service.search(filter(null,null,null,null,null,null,null,false,"shared-trace"),PageRequest.of(0,50)).getContent())
                .extracting(r->r.key().operationId()).containsExactly("recent","old");
    }
    @Test void defaultModeAndOutcomeUseEntireGroupWithoutDoubleCounting(){
        insert(1,"a","TRACE","INFO","r","t");insert(2,"b","APP","INFO","r","t");
        insert(3,"c","ACTION","INFO","r","t");insert(4,"c","TRACE","WARN","r","t");
        insert(5,"d","SECURITY","WARN","r","t");jdbc.update("UPDATE operation_log SET operation='rls:denied' WHERE id=5");
        assertThat(service.search(Filter.defaults(null,null),PageRequest.of(0,50)).getTotalElements()).isEqualTo(2);
        insert(6,null,"SECURITY","WARN","r","t");jdbc.update("UPDATE operation_log SET operation='auth:loginFailed' WHERE id=6");
        assertThat(service.search(Filter.defaults(null,null),PageRequest.of(0,50)).getTotalElements()).isEqualTo(3);
        assertThat(service.search(filter(null,null,null,null,null,Outcome.DENIED,null,false,null),PageRequest.of(0,50)).getContent()).extracting(OperationJournal.Row::primaryEventId).containsExactly(6L,5L);
        assertThat(service.search(filter(null,null,null,null,null,Outcome.WARNING,null,false,null),PageRequest.of(0,50)).getContent()).extracting(OperationJournal.Row::primaryEventId).containsExactly(3L);
        assertThat(service.search(filter(null,null,null,null,null,Outcome.SLOW,null,false,null),PageRequest.of(0,50))).isEmpty();
        jdbc.update("UPDATE operation_log SET n1=true WHERE id=4");
        assertThat(service.search(filter(null,null,null,null,null,null,null,true,null),PageRequest.of(0,50)).getContent()).extracting(OperationJournal.Row::primaryEventId).containsExactly(3L);
    }
    @Test void validatesPagesSortAndAuthorityBeforeReading(){
        assertThatThrownBy(()->service.search(all(),PageRequest.of(0,201))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.search(all(),PageRequest.of(0,50,Sort.by("payload desc; drop table")))).isInstanceOf(IllegalArgumentException.class);
        SecurityContextHolder.clearContext();
        assertThatThrownBy(()->service.search(all(),PageRequest.of(0,50))).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThatThrownBy(()->service.details(new Key(null,null,null,1L),PageRequest.of(0,50))).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThatThrownBy(()->new Key(null,null,null,null)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void groupKeySurvivesLatePrimaryEventAndDistinguishesInstances(){
        insert(1,"same","TRACE","INFO","r","t");
        var first=service.search(all(),PageRequest.of(0,50)).getContent().getFirst();
        insert(2,"same","ACTION","INFO","r","t");
        var second=service.search(all(),PageRequest.of(0,50)).getContent().getFirst();
        assertThat(second.key()).isEqualTo(first.key());assertThat(second.primaryEventId()).isEqualTo(2);
        insert(3,"same","ACTION","INFO","r","t");jdbc.update("UPDATE operation_log SET instance_id='other' WHERE id=3");
        assertThat(service.search(all(),PageRequest.of(0,50)).getTotalElements()).isEqualTo(2);
        jdbc.update("UPDATE operation_log SET payload=null WHERE instance_id='instance'");
        var details=service.details(first.key(),PageRequest.of(0,50)).orElseThrow();
        assertThat(details.payload()).isNull();assertThat(details.payloadEventId()).isNull();
        assertThat(details.events().getTotalElements()).isEqualTo(2);
    }
    @Test void eventEntryResolvesAuthoritativeGroupAndPreservesSelectedPayload(){
        insert(1,"one","ACTION","INFO","r","shared");insert(2,"one","TRACE","INFO","r","shared");
        insert(3,"other","TRACE","INFO","r","shared");insert(4,null,"ERROR","ERROR","r","shared");
        var action=service.detailsForEvent(1,PageRequest.of(0,50)).orElseThrow();
        assertThat(action.operation().key().operationId()).isEqualTo("one");
        assertThat(action.payloadEventId()).isEqualTo(1);assertThat(action.payload()).isEqualTo("{\"name\":\"action\"}");
        assertThat(action.events().getContent()).extracting(OperationJournal.Event::id).containsExactly(1L,2L);
        var trace=service.detailsForEvent(2,PageRequest.of(0,50)).orElseThrow();
        assertThat(trace.payloadEventId()).isEqualTo(2);assertThat(trace.operation().primaryEventId()).isEqualTo(1);
        assertThat(service.detailsForEvent(3,PageRequest.of(0,50)).orElseThrow().operation().key().operationId()).isEqualTo("other");
        assertThat(service.detailsForEvent(4,PageRequest.of(0,50)).orElseThrow().operation().key().eventId()).isEqualTo(4);
        assertThat(service.detailsForEvent(5,PageRequest.of(0,50))).isEmpty();
        jdbc.update("UPDATE operation_log SET payload=null WHERE id=1");
        assertThat(service.detailsForEvent(1,PageRequest.of(0,50)).orElseThrow().payloadEventId()).isEqualTo(2);
        SecurityContextHolder.clearContext();
        assertThatThrownBy(()->service.detailsForEvent(2,PageRequest.of(0,50))).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }

    @Test void normalizedKeysStillExpandAcrossWhitespaceAndLegacyRowsStaySeparate(){
        insert(1," one ","ACTION","INFO"," r ","t");
        insert(2,"one","ERROR","ERROR","r","t");
        insert(3," ","ERROR","ERROR","r","t");
        insert(4,null,"ERROR","ERROR","r","t");
        var page=service.search(filter(null,null,null,null,null,null,null,false,"one"),PageRequest.of(0,50));
        assertThat(page.getTotalElements()).isEqualTo(1);
        assertThat(page.getContent().getFirst().eventCount()).isEqualTo(2);
        assertThat(service.details(new Key("one","instance","r",null),PageRequest.of(0,50)).orElseThrow().events()).hasSize(2);
        assertThat(service.details(new Key(null,null,null,3L),PageRequest.of(0,50)).orElseThrow().events()).hasSize(1);
        assertThat(service.details(new Key(null,null,null,1L),PageRequest.of(0,50))).isEmpty();
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void selectiveLookupDoesNotAggregateWholeHistory() throws Exception {
        jdbc.execute(java.nio.file.Files.readString(java.nio.file.Path.of("scripts/telemetry-journal-keys-postgresql.sql")));
        jdbc.execute("CREATE INDEX journal_started ON operation_log(started_at)");
        jdbc.execute("CREATE INDEX journal_trace ON operation_log(trace_id)");
        jdbc.execute("CREATE INDEX journal_code ON operation_log(diagnostic_code)");
        jdbc.execute("CREATE INDEX journal_occurrence ON operation_log(occurrence_id)");
        jdbc.execute("INSERT INTO operation_log(id,operation_id,event_type,level,started_at,n1) SELECT n,'op-'||n,'ACTION','INFO',TIMESTAMPTZ '2026-01-01 00:00:00Z',false FROM generate_series(1,100000) n");
        jdbc.update("UPDATE operation_log SET operation_id='needle',started_at=? WHERE id=100000",Timestamp.from(now));
        jdbc.execute("ANALYZE operation_log");
        var method=OperationJournalService.class.getDeclaredMethod("cte",Filter.class,java.util.List.class);method.setAccessible(true);
        var params=new java.util.ArrayList<Object>();
        var cte=(String)method.invoke(null,filter(now.minusSeconds(1),now.plusSeconds(1),null,null,null,null,null,false,"needle"),params);
        var plan=jdbc.query("EXPLAIN (ANALYZE, BUFFERS) "+cte+" SELECT COUNT(*) FROM operations",(r,i)->r.getString(1),params.toArray());
        java.nio.file.Files.write(java.nio.file.Path.of("work/diagnostics-review-20261201/fix-journal-explain.txt"),plan);
        assertThat(String.join("\n",plan)).doesNotContain("Seq Scan on operation_log", "Disk Usage", "temp read", "temp written");
        var template=OperationJournalService.class.getDeclaredMethod("template",String.class,String.class);template.setAccessible(true);
        String card=(String)template.invoke(null,"op_key=? AND instance_key IS NULL AND run_key IS NULL","");
        var cardPlan=jdbc.query("EXPLAIN (ANALYZE, BUFFERS) "+card+" SELECT COUNT(*) FROM operations",(r,i)->r.getString(1),"needle");
        java.nio.file.Files.write(java.nio.file.Path.of("work/diagnostics-review-20261201/fix-card-explain.txt"),cardPlan);
        assertThat(String.join("\n",cardPlan)).doesNotContain("Seq Scan on operation_log", "Disk Usage", "temp read", "temp written");
        assertThat(service.search(filter(now.minusSeconds(1),now.plusSeconds(1),null,null,null,null,null,false,"needle"),PageRequest.of(0,50)).getTotalElements()).isEqualTo(1);
        var details=service.details(new Key("needle",null,null,null),PageRequest.of(0,50)).orElseThrow();
        assertThat(details.events()).hasSize(1);
    }
}
