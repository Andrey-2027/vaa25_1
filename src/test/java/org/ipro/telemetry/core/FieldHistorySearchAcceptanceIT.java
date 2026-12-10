package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Action;
import org.ipro.telemetry.api.FieldHistory.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * ДГ2-12.8: интеграционная и объёмная приёмка серверного поиска сохранённой истории.
 * Проверяет согласованность страниц и количества, охват за первыми 2000 событиями,
 * комбинации фильтров, границы суток MSK, удалённую/переименованную запись, маскирование,
 * старый payload и доступ без администратора. EXPLAIN ANALYZE строится по фактическому SQL
 * сервиса, а не по отдельно написанному запросу. Обычный B-tree не объявляется ускорением %текст%.
 */
class FieldHistorySearchAcceptanceIT {
    private static final int VOLUME=100_000;
    private static final Instant OLD=Instant.parse("2026-10-01T00:00:00Z");
    /** 2026-12-01 00:00 Europe/Moscow. */
    private static final Instant FROM=Instant.parse("2026-11-30T21:00:00Z");
    /** 2026-12-02 00:00 Europe/Moscow. */
    private static final Instant TO=Instant.parse("2026-12-01T21:00:00Z");
    private static final Instant BULK_START=Instant.parse("2026-11-01T00:00:00Z");
    private static final ObjectMapper JSON=new ObjectMapper();

    @Test void h2VolumeAcceptance() throws Exception {
        verify("jdbc:h2:mem:history_acceptance_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }

    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlVolumeAcceptance() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url,String user,String password) throws Exception {
        boolean h2=url.startsWith("jdbc:h2:");String product=h2?"H2":"PostgreSQL";
        var previous=SecurityContextHolder.getContext();
        try(var f=new FieldAuditTransactionsIT.Fixture(url,user,password)) {
            if(h2)try(var connection=f.source.getConnection()) {
                ScriptUtils.executeSqlScript(connection,new FileSystemResource("scripts/telemetry-history-search-h2.sql"));
            }
            var admin=SecurityContextHolder.createEmptyContext();admin.setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(admin);

            var corpus=JSON.readTree(Path.of("platform-telemetry/src/test/resources/history-search-cases.json").toFile());
            var rich=(ArrayNode)corpus.path("payloads").path("rich").deepCopy();
            rich.addObject().put("field","needle").put("old","before-target").put("new","after-target");
            String richPayload=rich.toString();
            String unversionedPayload=corpus.path("payloads").path("unversionedRows").toString();
            String maskedPayload="[{\"field\":\"secret\",\"old\":\"***\",\"new\":\"***\","
                    +"\"oldValue\":{\"kind\":\"MASKED\"},\"newValue\":{\"kind\":\"MASKED\"},"
                    +"\"newReference\":{\"id\":\"HIDDEN-REF\",\"name\":\"HIDDEN-NAME\"}}]";
            String legacyPayload="[{\"field\":\"LegacyNote\",\"old\":\"старое значение\",\"new\":\"новое значение\"}]";
            String renamedPayload="[{\"field\":\"name\",\"old\":\"Прежнее имя\",\"new\":\"Новое имя\"}]";
            String deletedPayload="[{\"field\":\"name\",\"old\":\"Удалённая запись\",\"new\":null}]";

            // The target is the oldest event: with 100 000 newer rows it is far beyond the first 2000.
            long target=insert(f,h2,OLD.plusSeconds(1),"UPDATE","Document","target-1","alice","trace-target",
                    "HISTORIC-1","Старое имя",2,richPayload);
            long masked=insert(f,h2,OLD.plusSeconds(2),"UPDATE","MaskedDocument","masked-1","masker","trace-mask",
                    "MASKED-1","Маскированная запись",2,maskedPayload);
            long legacy=insert(f,h2,OLD.plusSeconds(3),"UPDATE","Legacy","legacy-1","legacy-user","trace-legacy",
                    null,null,null,legacyPayload);
            long unversioned=insert(f,h2,OLD.plusSeconds(4),"UPDATE","unversionedRows","rows-1","legacy-user",null,
                    null,null,null,unversionedPayload);
            long deleted=insert(f,h2,OLD.plusSeconds(5),"DELETE","DeletedDocument","gone-1","deleter","trace-gone",
                    "GONE-1","Удалённая запись",2,deletedPayload);
            long renamedOld=insert(f,h2,OLD.plusSeconds(6),"UPDATE","RenamedDocument","ren-1","renamer","trace-ren",
                    "RENAMED-1","Прежнее имя",2,renamedPayload);
            long renamedNew=insert(f,h2,OLD.plusSeconds(7),"UPDATE","RenamedDocument","ren-1","renamer","trace-ren",
                    "RENAMED-1","Новое имя",2,renamedPayload);
            long before=insert(f,h2,FROM.minusSeconds(1),"UPDATE","Boundary","before","clock",null,null,null,2,"[]");
            long start=insert(f,h2,FROM,"UPDATE","Boundary","start","clock",null,null,null,2,"[]");
            long end=insert(f,h2,TO,"UPDATE","Boundary","end","clock",null,null,null,2,"[]");
            long after=insert(f,h2,TO.plusSeconds(1),"UPDATE","Boundary","after","clock",null,null,null,2,"[]");
            int special=11;

            bulk(f,h2);

            var probe=new ProbeJdbc(f.jdbc);FieldHistory service=new FieldAuditQueryService(probe);
            assertThat(service.count(Filter.all())).isEqualTo(special+VOLUME);

            // Page and count agree on the volume set; offsets beyond the first 2000 remain exact.
            var bulk=filter(null,null,"Bulk",null,null,Set.of(),null,null,null,null,null,null);
            probe.reset();
            assertThat(service.count(bulk)).isEqualTo(VOLUME);
            assertThat(probe.counts.get()).isEqualTo(1);assertThat(probe.selects.get()).isZero();
            probe.reset();
            var first=service.search(bulk,new Offset(0,50,Sort.unsorted()));
            assertThat(probe.counts.get()).isEqualTo(1);assertThat(probe.selects.get()).isEqualTo(1);
            var second=service.search(bulk,new Offset(50,50,Sort.unsorted()));
            assertThat(first.getTotalElements()).isEqualTo(VOLUME);assertThat(first).hasSize(50);
            assertThat(second.getTotalElements()).isEqualTo(VOLUME);assertThat(second).hasSize(50);
            assertThat(first.getContent()).extracting(FieldHistory.Row::id)
                    .doesNotContainAnyElementsOf(second.getContent().stream().map(FieldHistory.Row::id).toList());
            var pageAfter2000=service.search(bulk,new Offset(2000,50,Sort.unsorted()));
            assertThat(pageAfter2000.getTotalElements()).isEqualTo(VOLUME);assertThat(pageAfter2000).hasSize(50);
            var pastEnd=service.search(bulk,new Offset(VOLUME,50,Sort.unsorted()));
            assertThat(pastEnd.getTotalElements()).isEqualTo(VOLUME);assertThat(pastEnd).isEmpty();

            // Record extent, stable navigation, filter options and count-free fetch are read paths too.
            var extent=service.range("Bulk","1").orElseThrow();
            assertThat(extent.total()).isEqualTo(1);assertThat(extent.first()).isEqualTo(extent.last());
            var located=service.locate(bulk,Sort.unsorted(),first.getContent().get(0).id(),0).orElseThrow();
            assertThat(located.index()).isZero();assertThat(located.total()).isEqualTo(VOLUME);
            var nextLocated=service.locate(bulk,Sort.unsorted(),first.getContent().get(0).id(),1).orElseThrow();
            assertThat(nextLocated.index()).isEqualTo(1);
            assertThat(service.options(FieldHistory.Option.ENTITY,"Bulk",Set.of(),0,20)).containsExactly("Bulk");
            assertThat(service.options(FieldHistory.Option.USER_ID,"bulk",Set.of(),0,20)).contains("bulk-user");
            assertThat(service.options(FieldHistory.Option.ENTITY,"",Set.of("Bulk"),0,20)).containsExactly("Bulk");
            probe.reset();
            assertThat(service.fetch(bulk,new Offset(0,50,Sort.unsorted()))).hasSize(50);
            assertThat(probe.counts.get()).isZero();assertThat(probe.selects.get()).isEqualTo(1);

            // The unique match is the oldest row, outside the first 2000 by changed_at DESC.
            var beyond2000=service.search(filter(null,null,null,null,null,Set.of(),null,null,"status","Черновик",null,null),
                    new Offset(0,20,Sort.unsorted()));
            assertThat(beyond2000.getTotalElements()).isEqualTo(1);
            assertThat(beyond2000.getContent()).extracting(FieldHistory.Row::id).containsExactly(target);
            assertThat(service.search(Filter.all(),new Offset(2000,50,Sort.unsorted())).getContent())
                    .extracting(FieldHistory.Row::id).doesNotContain(target);

            // Old and new values of the selected field are both searchable; the other field is not substituted.
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,"status","Черновик",null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,"status","Согласован",null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,"Черновик",null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,"status","Срочно",null,null),0);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,"before-target",null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,"after-target",null,null),1);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"after-target",null),1);

            // All filters are ANDed; a non-matching action or trace removes the same event.
            var combined=filter(OLD,OLD.plusSeconds(10),"Document","target-1","alice",Set.of(Action.UPDATE),
                    "HISTORIC-1","старое","status","Согласован","Срочно","trace-target");
            expect(service,combined,1);
            expect(service,filter(OLD,OLD.plusSeconds(10),"Document","target-1","alice",Set.of(Action.DELETE),
                    "HISTORIC-1","старое","status","Согласован","Срочно","trace-target"),0);
            expect(service,filter(OLD,OLD.plusSeconds(10),"Document","target-1","alice",Set.of(Action.UPDATE),
                    "HISTORIC-1","старое","status","Согласован","Срочно","trace-other"),0);

            // Day boundaries: [2026-12-01 00:00 MSK, 2026-12-02 00:00 MSK).
            var day=filter(FROM,TO,"Boundary",null,null,Set.of(),null,null,null,null,null,null);
            expect(service,day,1);
            assertThat(service.search(day,new Offset(0,20,Sort.unsorted())).getContent())
                    .extracting(FieldHistory.Row::id).containsExactly(start).doesNotContain(before,end,after);
            expect(service,filter(FROM,null,"Boundary",null,null,Set.of(),null,null,null,null,null,null),3);
            expect(service,filter(null,TO,"Boundary",null,null,Set.of(),null,null,null,null,null,null),2);

            // A removed business record remains searchable by saved entity/id and historical label.
            expect(service,filter(null,null,"DeletedDocument","gone-1",null,Set.of(),null,null,null,null,null,null),1);
            expect(service,filter(null,null,"DeletedDocument",null,null,Set.of(),"GONE-1","удалённая",null,null,null,null),1);
            var deletedDetails=service.details(deleted).orElseThrow();
            assertThat(deletedDetails.row().payloadAvailable()).isTrue();
            assertThat(JSON.readTree(deletedDetails.payload())).isEqualTo(JSON.readTree(deletedPayload));
            // Renamed events keep the name saved with each event, not the current name.
            expect(service,filter(null,null,"RenamedDocument","ren-1",null,Set.of(),null,null,null,null,null,null),2);
            expect(service,filter(null,null,"RenamedDocument",null,null,Set.of(),null,"прежнее",null,null,null,null),1);
            expect(service,filter(null,null,"RenamedDocument",null,null,Set.of(),null,"новое имя",null,null,null,null),1);
            assertThat(service.search(filter(null,null,"RenamedDocument",null,null,Set.of(),null,"прежнее",null,null,null,null),
                    new Offset(0,20,Sort.unsorted())).getContent()).extracting(FieldHistory.Row::id).containsExactly(renamedOld);
            assertThat(service.search(filter(null,null,"RenamedDocument",null,null,Set.of(),null,"новое имя",null,null,null,null),
                    new Offset(0,20,Sort.unsorted())).getContent()).extracting(FieldHistory.Row::id).containsExactly(renamedNew);

            // Masking: the field path is known, hidden old/new/reference values and the mask text are not matches.
            expect(service,filter(null,null,"MaskedDocument",null,null,Set.of(),null,null,"secret",null,null,null),1);
            expect(service,filter(null,null,"MaskedDocument",null,null,Set.of(),null,null,"secret","HIDDEN-REF",null,null),0);
            expect(service,filter(null,null,"MaskedDocument",null,null,Set.of(),null,null,null,"HIDDEN-NAME",null,null),0);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"HIDDEN-",null),0);
            expect(service,filter(null,null,null,null,null,Set.of(),null,null,null,null,"***",null),0);

            // Legacy and intermediate payloads stay searchable and are not rewritten or upgraded.
            expect(service,filter(null,null,"Legacy",null,null,Set.of(),null,null,"LegacyNote","старое",null,null),1);
            expect(service,filter(null,null,"unversionedRows",null,null,Set.of(),null,null,"LegacyRows.quantity","9",null,null),1);
            expect(service,filter(null,null,"unversionedRows",null,null,Set.of(),null,null,null,null,"Историческая строка",null),1);
            String legacySaved=f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",String.class,legacy);
            var legacyDetails=service.details(legacy).orElseThrow();
            assertThat(legacyDetails.row().payloadVersion()).isNull();
            assertThat(legacyDetails.row().historicalNameAvailable()).isFalse();
            assertThat(JSON.readTree(legacyDetails.payload())).isEqualTo(JSON.readTree(legacySaved));
            assertThat(f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",String.class,legacy))
                    .isEqualTo(legacySaved);
            assertThat(f.jdbc.queryForObject("SELECT payload_version FROM entity_change_log WHERE id=?",Integer.class,unversioned))
                    .isNull();

            // Query budget does not grow with page size; service SQL never reads business tables.
            for(int size:new int[]{1,50,200}) {
                probe.reset();
                assertThat(service.search(bulk,new Offset(0,size,Sort.unsorted())).getTotalElements()).isEqualTo(VOLUME);
                assertThat(probe.counts.get()).as("count for size "+size).isEqualTo(1);
                assertThat(probe.selects.get()).as("page for size "+size).isEqualTo(1);
            }
            probe.reset();
            service.search(bulk,new Offset(0,50,Sort.unsorted()));
            service.details(target);
            service.summaries(List.of(target,masked,legacy));
            assertThat(probe.sql).allSatisfy(sql->assertThat(sql.toLowerCase(Locale.ROOT))
                    .contains("entity_change_log").doesNotContain("setting_value"));
            probe.reset();
            service.range("Bulk","1");service.locate(bulk,Sort.unsorted(),first.getContent().get(0).id(),0);
            service.fetch(bulk,new Offset(0,50,Sort.unsorted()));service.options(FieldHistory.Option.ENTITY,"Bulk",Set.of(),0,20);
            assertThat(probe.sql).allSatisfy(sql->assertThat(sql.toLowerCase(Locale.ROOT))
                    .contains("entity_change_log").doesNotContain("setting_value"));
            probe.reset();
            assertThat(service.details(target)).isPresent();assertThat(probe.selects.get()).isEqualTo(1);
            probe.reset();
            assertThat(service.summaries(List.of(target,masked,legacy))).hasSize(3);assertThat(probe.selects.get()).isEqualTo(1);

            // Access is denied before JDBC for a non-admin/anonymous caller, including an empty summary batch.
            var denied=SecurityContextHolder.createEmptyContext();denied.setAuthentication(
                    new UsernamePasswordAuthenticationToken("reader","unused",List.of(new SimpleGrantedAuthority("ROLE_USER"))));
            SecurityContextHolder.setContext(denied);probe.reset();
            assertThatThrownBy(()->service.count(Filter.all())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.search(Filter.all(),new Offset(0,20,Sort.unsorted()))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.details(target)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.summaries(List.of(target))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.summaries(List.of())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.range("Bulk","1")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.locate(Filter.all(),Sort.unsorted(),target,0)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.fetch(Filter.all(),new Offset(0,20,Sort.unsorted()))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.options(FieldHistory.Option.ENTITY,"Bulk",Set.of(),0,20)).isInstanceOf(AccessDeniedException.class);
            SecurityContextHolder.clearContext();probe.reset();
            assertThatThrownBy(()->service.count(Filter.all())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.search(Filter.all(),new Offset(0,20,Sort.unsorted()))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.range("Bulk","1")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.locate(Filter.all(),Sort.unsorted(),target,0)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.fetch(Filter.all(),new Offset(0,20,Sort.unsorted()))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->service.options(FieldHistory.Option.ENTITY,"Bulk",Set.of(),0,20)).isInstanceOf(AccessDeniedException.class);
            assertThat(probe.total()).isZero();
            SecurityContextHolder.setContext(admin);

            // Cost: EXPLAIN ANALYZE of the exact page SQL, then of the %text% quick search.
            long startNanos=System.nanoTime();
            var narrow=filter(BULK_START,BULK_START.plusSeconds(60),"Bulk",null,null,Set.of(),null,null,null,null,null,null);
            probe.reset();var narrowPage=service.search(narrow,new Offset(0,50,Sort.unsorted()));
            long structuredNanos=System.nanoTime()-startNanos;
            assertThat(narrowPage.getTotalElements()).isEqualTo(59);assertThat(narrowPage).hasSize(50);
            var structuredPlan=explain(f,h2,probe.lastSelect,probe.lastArgs);
            probe.reset();
            long textNanos=System.nanoTime();
            var textPage=service.search(filter(null,null,null,null,null,Set.of(),null,null,null,null,"after-target",null),
                    new Offset(0,50,Sort.unsorted()));
            textNanos=System.nanoTime()-textNanos;
            assertThat(textPage.getTotalElements()).isEqualTo(1);
            assertThat(textPage.getContent()).extracting(FieldHistory.Row::id).containsExactly(target);
            var textPlan=explain(f,h2,probe.lastSelect,probe.lastArgs);
            Path output=Path.of("work/diagnostics-dg2-12-8");Files.createDirectories(output);
            String suffix=h2?"h2":"postgresql";
            Files.writeString(output.resolve("explain-"+suffix+"-structured.txt"),
                    String.join("\n",structuredPlan)+"\n");
            Files.writeString(output.resolve("explain-"+suffix+"-text.txt"),String.join("\n",textPlan)+"\n");
            String structured=String.join("\n",structuredPlan),text=String.join("\n",textPlan);
            if(h2) {
                assertThat(structured+text).containsIgnoringCase("entity_change_log");
            } else {
                assertThat(structured).containsAnyOf("ix_ecl_time_id","ix_ecl_entity")
                        .doesNotContain("Seq Scan on entity_change_log");
                var indexDefinitions=f.jdbc.queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname=? AND tablename='entity_change_log'",
                        String.class,f.schema);
                assertThat(indexDefinitions).noneMatch(definition->definition.toLowerCase(Locale.ROOT).contains("payload"));
                assertThat(text).doesNotContain("Index Cond: (payload");
            }
            List<String> h2Indexes=new ArrayList<>();
            try(var connection=f.source.getConnection();var indexes=connection.getMetaData()
                    .getIndexInfo(null,f.schema,"entity_change_log",false,false)) {
                while(indexes.next())if(indexes.getString("INDEX_NAME")!=null)h2Indexes.add(indexes.getString("INDEX_NAME"));
            }
            assertThat(h2Indexes).noneMatch(name->name.toLowerCase(Locale.ROOT).contains("payload"));
            assertThat(f.sink.getState().failedBatches()).isZero();
            System.out.printf("FIELD_HISTORY_ACCEPTANCE product=%s events=%d pageCount=1 pageSelects=1 "
                            +"detailsSelects=1 summariesSelects=1 structuredMs=%.1f textMs=%.1f "
                            +"structuredPlan=%s textPlan=%s%n",
                    product,special+VOLUME,structuredNanos/1_000_000.0,textNanos/1_000_000.0,
                    firstLine(structuredPlan),firstLine(textPlan));
        } finally {SecurityContextHolder.setContext(previous);}
    }

    private static List<String> explain(FieldAuditTransactionsIT.Fixture f,boolean h2,String sql,Object[] args) {
        return f.jdbc.query((h2?"EXPLAIN ANALYZE ":"EXPLAIN (ANALYZE, BUFFERS) ")+sql,(r,i)->r.getString(1),args);
    }

    private static String firstLine(List<String> plan) {
        return plan.isEmpty()?"-":plan.get(0).trim().replaceAll("\\s+"," ").replace(' ','_');
    }

    private static void bulk(FieldAuditTransactionsIT.Fixture f,boolean h2) {
        String cast=h2?"? FORMAT JSON":"CAST(? AS jsonb)";
        String sql="INSERT INTO entity_change_log(changed_at,change_type,entity,entity_id,user_id,field_count,payload)"
                +" VALUES(?,?,?,?,?,?,"+cast+")";
        var batch=new ArrayList<Object[]>(1000);
        for(int i=1;i<=VOLUME;i++) {
            batch.add(new Object[]{Timestamp.from(BULK_START.plusSeconds(i)),"UPDATE","Bulk",Integer.toString(i),"bulk-user",1,
                    "[{\"field\":\"quantity\",\"old\":\"1\",\"new\":\"2\"}]"});
            if(batch.size()==1000){f.jdbc.batchUpdate(sql,batch);batch.clear();}
        }
        if(!batch.isEmpty())f.jdbc.batchUpdate(sql,batch);
    }

    private static long insert(FieldAuditTransactionsIT.Fixture f,boolean h2,Instant time,String type,String entity,
                               String entityId,String user,String trace,String code,String name,Integer version,
                               String payload) {
        String cast=h2?"? FORMAT JSON":"CAST(? AS jsonb)";
        f.jdbc.update("INSERT INTO entity_change_log(changed_at,change_type,entity,entity_id,user_id,trace_id,field_count,"
                        +"record_code,record_name,payload_version,payload) VALUES(?,?,?,?,?,?,?,?,?,?,"+cast+")",
                Timestamp.from(time),type,entity,entityId,user,trace,1,code,name,version,payload);
        return f.jdbc.queryForObject("SELECT MAX(id) FROM entity_change_log",Long.class);
    }

    private static void expect(FieldHistory service,Filter filter,long expected) {
        var page=service.search(filter,new Offset(0,20,Sort.unsorted()));
        assertThat(page.getTotalElements()).as(filter.toString()).isEqualTo(expected);
        assertThat(service.count(filter)).as(filter.toString()).isEqualTo(expected);
        assertThat(page.getContent()).hasSize((int)Math.min(20,expected));
    }

    private static Filter filter(Instant from,Instant to,String entity,String id,String user,Set<Action> actions,
                                 String code,String name,String field,String value,String quick,String trace) {
        return new Filter(from,to,entity,id,user,actions,code,name,field,value,quick,trace);
    }

    private static final class ProbeJdbc extends JdbcTemplate {
        final AtomicInteger counts=new AtomicInteger(),selects=new AtomicInteger();
        final List<String> sql=new ArrayList<>();
        String lastSelect;Object[] lastArgs=new Object[0];
        ProbeJdbc(JdbcTemplate source){super(source.getDataSource());}
        int total(){return counts.get()+selects.get();}
        void reset(){counts.set(0);selects.set(0);sql.clear();lastSelect=null;lastArgs=new Object[0];}
        @Override public <T> T queryForObject(String statement,Class<T> type,Object...args) {
            counts.incrementAndGet();sql.add(statement);return super.queryForObject(statement,type,args);
        }
        @Override public <T> List<T> query(String statement,RowMapper<T> mapper,Object...args) {
            selects.incrementAndGet();sql.add(statement);lastSelect=statement;lastArgs=args.clone();
            return super.query(statement,mapper,args);
        }
    }

    private record Offset(long offset,int size,Sort sort) implements Pageable {
        public int getPageNumber(){return Math.toIntExact(offset/size);}public int getPageSize(){return size;}
        public long getOffset(){return offset;}public Sort getSort(){return sort;}
        public Pageable next(){return new Offset(offset+size,size,sort);}
        public Pageable previousOrFirst(){return new Offset(Math.max(0,offset-size),size,sort);}
        public Pageable first(){return new Offset(0,size,sort);}
        public Pageable withPage(int page){return new Offset((long)page*size,size,sort);}
        public boolean hasPrevious(){return offset>0;}
    }
}
