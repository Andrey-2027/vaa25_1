package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.QuerySortOrder;
import com.vaadin.flow.data.provider.SortDirection;
import org.ipro.telemetry.api.FieldHistory.Row;
import org.ipro.telemetry.core.FieldAuditQueryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** Real FilterGrid -> FieldHistory -> DB, without loading the complete period into the UI. */
class HistoryGridAdapterPersistenceIT {
    @Test void h2ServerAdapter() throws Exception {
        verify("jdbc:h2:mem:history_grid_"+UUID.randomUUID()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlServerAdapter() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url,String user,String password) throws Exception {
        var oldSecurity=SecurityContextHolder.getContext();var oldUi=UI.getCurrent();UI.setCurrent(new UI());
        var source=new DriverManagerDataSource(url,user,password);var root=new JdbcTemplate(source);
        String schema="history_grid_"+UUID.randomUUID().toString().replace("-","");root.execute("CREATE SCHEMA "+schema);source.setSchema(schema);
        var jdbc=new JdbcTemplate(source);
        try {
            jdbc.execute("CREATE TABLE entity_change_log(id bigint PRIMARY KEY,changed_at timestamp with time zone NOT NULL,"
                    +"change_type varchar(10),entity varchar(200),entity_id varchar(100),user_id varchar(100),trace_id varchar(40),"
                    +"field_count int,record_code varchar(200),record_name varchar(500),payload_version int,operation_id varchar(64),instance_id varchar(256),run_id varchar(256),payload "
                    +(url.startsWith("jdbc:h2:")?"JSON":"JSONB")+" NOT NULL)");
            if(url.startsWith("jdbc:h2:"))try(var c=source.getConnection()) {
                ScriptUtils.executeSqlScript(c,new FileSystemResource("scripts/telemetry-history-search-h2.sql"));
            }
            var rows=new ArrayList<Object[]>();
            for(int i=1;i<=2105;i++)rows.add(new Object[]{(long)i,Timestamp.from(Instant.parse("2026-12-01T10:00:00Z")),
                    Integer.toString(i),i==1?"alice":"other",i==1?"HISTORIC-ONLY":"C-"+i,i==1?"Удалённая запись":null,
                    i==1?"[{\"field\":\"status\",\"old\":\"old-needle\",\"new\":\"changed\"}]":"[]"});
            jdbc.batchUpdate("INSERT INTO entity_change_log(id,changed_at,change_type,entity,entity_id,user_id,field_count,record_code,record_name,payload)"
                    +" VALUES(?,?,'UPDATE','Document',?,?,1,?,?,"+(url.startsWith("jdbc:h2:")?"? FORMAT JSON":"CAST(? AS jsonb)")+")",rows);
            var admin=SecurityContextHolder.createEmptyContext();admin.setAuthentication(new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(admin);
            var probe=new ProbeJdbc(jdbc);var service=new FieldAuditQueryService(probe);
            var grid=new HistoryGridAdapter(service);
            grid.addServerColumn("eventId","ID","id",Row::id);grid.addServerColumn("who","Кто","userId",Row::userId);
            grid.addServerColumn("field","Поле",null,Row::entity);grid.addServerColumn("value","Значение",null,Row::recordName);
            var who=new TextField();var field=new TextField();var value=new TextField();
            HistoryGridAdapterTest.bind(grid,"who",HistoryGridAdapter.TextCriterion.USER_ID,who);
            HistoryGridAdapterTest.bind(grid,"field",HistoryGridAdapter.TextCriterion.FIELD_PATH,field);
            HistoryGridAdapterTest.bind(grid,"value",HistoryGridAdapter.TextCriterion.VALUE_TEXT,value);
            grid.build();grid.setPeriod(Instant.parse("2026-11-30T21:00:00Z"),Instant.parse("2026-12-01T21:00:00Z"));
            var provider=grid.getGrid().getDataProvider();
            assertThat(provider.size(new Query<>())).isEqualTo(2105);
            var page=provider.fetch(new Query<>(2000,50,List.of(new QuerySortOrder("eventId",SortDirection.DESCENDING)),null,null)).toList();
            assertThat(page).hasSize(50);assertThat(page.getFirst().id()).isEqualTo(105);assertThat(page.getLast().id()).isEqualTo(56);
            var adjacent=service.locate(grid.filter(),org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC,"id"),56,1).orElseThrow();
            assertThat(adjacent.row().id()).isEqualTo(55);assertThat(adjacent.index()).isEqualTo(2050);assertThat(adjacent.total()).isEqualTo(2105);
            grid.setQuickSearchTerm("needle");who.setValue("alice");field.setValue("status");value.setValue("old-needle");
            assertThat(provider.size(new Query<>())).isEqualTo(1);
            assertThat(provider.fetch(new Query<>(0,20,List.of(),null,null)).toList()).extracting(Row::id).containsExactly(1L);
            value.setValue("missing");assertThat(provider.size(new Query<>())).isZero();
            assertThat(provider.fetch(new Query<>(0,20,List.of(),null,null)).toList()).isEmpty();
            grid.resetFilters();assertThat(provider.size(new Query<>())).isEqualTo(2105);
            var state=new DiagnosticsState();
            state.period(new DiagnosticsState.Period(DiagnosticsState.Preset.CUSTOM,Instant.parse("2026-11-30T21:00:00Z"),Instant.parse("2026-12-02T21:00:00Z"),Instant.parse("2026-12-02T21:00:00Z")));
            var panel=new HistoryPanel(service,state,new HistoryLabels());var uiProvider=panel.grid().getDataProvider();
            for(String scenario:List.of("initial","scroll","filter","reset")){
                if(scenario.equals("filter"))panel.adapter().setQuickSearchTerm("needle");
                if(scenario.equals("reset"))panel.adapter().resetFilters();
                probe.reset();if(!scenario.equals("scroll"))uiProvider.size(new Query<>());
                var displayed=uiProvider.fetch(new Query<>(scenario.equals("scroll")?50:0,50,List.of(),null,null)).toList();
                assertThat(probe.counts).isEqualTo(scenario.equals("scroll")?0:1);
                assertThat(probe.pages).isEqualTo(1);assertThat(probe.summaries).isEqualTo(1);
                assertThat(displayed).hasSize(scenario.equals("filter")?1:50);
                if(scenario.equals("filter"))assertThat(displayed.getFirst().id()).isEqualTo(1L);
                System.out.printf("HISTORY_PANEL product=%s scenario=%s counts=%d pages=%d summaries=%d rows=%d%n",url.startsWith("jdbc:h2:")?"H2":"PostgreSQL",scenario,probe.counts,probe.pages,probe.summaries,displayed.size());
            }
            // DG2-14.3: the same lane opens by key without a seed event or the list's period.
            var workspace=new HistoryWorkspace(service,new DiagnosticsState(),new HistoryLabels(),
                    new HistoryNavigation(org.mockito.Mockito.mock(org.ipro.telemetry.api.OperationJournal.class),null,null,0,null));
            workspace.openRecord(new DiagnosticsState.HistoryRecord("Document","1"));
            var lane=workspace.lane();var laneProvider=lane.grid().getDataProvider();
            assertThat(lane.grid().asSingleSelect().getValue().id()).isEqualTo(1);
            assertThat(lane.position().savedDetails().payload()).contains("old-needle");
            assertThat(laneProvider.size(new Query<>())).isEqualTo(1);
            assertThat(laneProvider.fetch(new Query<>(0,50,List.of(),null,null)).toList()).extracting(Row::id).containsExactly(1L);
            lane.adapter().resetFilters();assertThat(laneProvider.size(new Query<>())).isEqualTo(1);
            workspace.openRecord(new DiagnosticsState.HistoryRecord("Document","999999"));
            assertThat(workspace.lane().grid().asSingleSelect().getValue()).isNull();
            assertThat(workspace.lane().grid().getDataProvider().size(new Query<>())).isZero();
            SecurityContextHolder.clearContext();
            assertThatThrownBy(()->provider.size(new Query<>())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->provider.fetch(new Query<>(0,20,List.of(),null,null)).toList()).isInstanceOf(AccessDeniedException.class);
            System.out.printf("HISTORY_GRID_ADAPTER product=%s events=2105 matchedBeyond2000=1%n",url.startsWith("jdbc:h2:")?"H2":"PostgreSQL");
        } finally {
            try {jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
            finally {SecurityContextHolder.setContext(oldSecurity);UI.setCurrent(oldUi);}
        }
    }
    private static final class ProbeJdbc extends JdbcTemplate {
        int counts,pages,summaries;
        ProbeJdbc(JdbcTemplate source){super(source.getDataSource());}
        void reset(){counts=pages=summaries=0;}
        @Override public <T> T queryForObject(String sql,Class<T> type,Object...args){counts++;return super.queryForObject(sql,type,args);}
        @Override public <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object...args){
            if(sql.startsWith("SELECT id,payload_version,payload"))summaries++;else pages++;
            return super.query(sql,mapper,args);
        }
    }

}
