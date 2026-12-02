package org.ip.views.admin;

import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.StreamResourceRegistry;
import org.ipro.telemetry.api.OperationJournal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.*;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiagnosticsSearchTest {
    private final OperationJournal operations=mock(OperationJournal.class);
    private final DiagnosticsState state=new DiagnosticsState(Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"),ZoneOffset.UTC));
    private UI ui;
    @BeforeEach void setup(){
        var session=mock(VaadinSession.class);when(session.hasLock()).thenReturn(true);when(session.getState()).thenReturn(com.vaadin.flow.server.VaadinSessionState.OPEN);
        when(session.getResourceRegistry()).thenReturn(new StreamResourceRegistry(session));when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class,RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        ui=new UI();ui.getInternals().setSession(session);VaadinSession.setCurrent(session);UI.setCurrent(ui);
        doAnswer(c->Page.empty(c.getArgument(1))).when(operations).search(any(),any());
    }
    @AfterEach void clear(){UI.setCurrent(null);VaadinSession.setCurrent(null);ui=null;}
    static OperationJournal.Row row(long id,String op){return new OperationJournal.Row(new OperationJournal.Key(op,"instance","run",null),id,id+100,
            Instant.parse("2026-11-30T09:00:00Z"),"ACTION","alice","save:Nomenclature","Nomenclature","1",100.0,1,1.0,OperationJournal.Outcome.OK,false,2,"shared",null,null,null);}
    private OperationJournal.Details details(OperationJournal.Row row){return new OperationJournal.Details(row,null,null,Page.empty());}
    private DiagnosticsSearchDialog search(){return new DiagnosticsSearchDialog(operations,state,"shared",5,null,"TRACE хранится 72 ч.");}
    @Test void explicitGlobalSearchDoesNotMutateTheSourceFiltersOrPeriod(){
        state.tab(DiagnosticsState.Tab.ERRORS);state.exactId("source-filter");var period=state.period();var refreshes=new ArrayList<DiagnosticsState.Period>();var terms=new ArrayList<String>();
        var header=new DiagnosticsHeader(state,refreshes::add);header.onSearch(terms::add);
        ((TextField)ReflectionTestUtils.getField(header,"exact")).setValue(" 67F7D939-E6DE-4CDB-BB5A-6D36DC1DA161 ");
        assertThat(refreshes).isEmpty();assertThat(state.exactId()).isEqualTo("source-filter");
        button(header,"Найти операцию").click();assertThat(terms).containsExactly("67f7d939-e6de-4cdb-bb5a-6d36dc1da161");
        assertThat(state.period()).isSameAs(period);assertThat(state.tab()).isEqualTo(DiagnosticsState.Tab.ERRORS);
    }
    @Test void wholeHistoryIsAnExplicitSearchScopeAndDoesNotChangeSourceState(){
        state.tab(DiagnosticsState.Tab.TRACE);var period=state.period();var dialog=search();
        assertThat(dialog.filter().from()).isEqualTo(period.from());assertThat(dialog.filter().mode()).isEqualTo(OperationJournal.Mode.ALL);
        assertThat(spans(dialog)).anyMatch(t->t.contains("Совпадений нет")&&t.contains("72 ч"));
        button(dialog,"Искать за весь доступный срок").click();assertThat(dialog.filter().from()).isNull();assertThat(dialog.filter().to()).isNull();
        assertThat(state.period()).isSameAs(period);assertThat(state.tab()).isEqualTo(DiagnosticsState.Tab.TRACE);
    }
    @Test void matchesAreChosenExplicitlyAndTheSelectedEventIsNotReplacedByThePrimary(){
        var first=row(1,"one");var second=row(2,"two");
        doAnswer(c->new PageImpl<>(List.of(first,second),c.getArgument(1),2)).when(operations).search(any(),any());
        when(operations.detailsForEvent(eq(second.matchedEventId()),any())).thenReturn(Optional.of(details(second)));
        when(operations.locate(any(),any(),eq(second.key()))).thenReturn(Optional.of(new OperationJournal.Position(second,1,2)));
        var dialog=search();ui.add(dialog);dialog.open();
        assertThat(dialog.grid().asSingleSelect().getValue()).isNull();assertThat(button(dialog,"Открыть операцию").isEnabled()).isFalse();
        dialog.grid().select(second);button(dialog,"Открыть совпавшее событие").click();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        verify(operations).detailsForEvent(eq(102L),any());verify(operations,never()).detailsForEvent(eq(2L),any());
        var operation=walk(ui).filter(OperationDetailsView.class::isInstance).map(OperationDetailsView.class::cast).findFirst().orElseThrow();operation.getCancelButton().click();
        assertThat(dialog.grid().asSingleSelect().getValue().key()).isEqualTo(second.key());assertThat(dialog.isOpened()).isTrue();
    }
    @Test void deletionOnReturnClearsSelectionWithoutChoosingTheNeighbour(){
        var first=row(1,"one");var other=row(2,"two");
        doAnswer(c->new PageImpl<>(List.of(first,other),c.getArgument(1),2)).when(operations).search(any(),any());
        when(operations.details(eq(first.key()),any())).thenReturn(Optional.of(details(first)),Optional.empty());
        var dialog=search();ui.add(dialog);dialog.open();dialog.grid().select(first);button(dialog,"Открыть операцию").click();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        var operation=walk(ui).filter(OperationDetailsView.class::isInstance).map(OperationDetailsView.class::cast).findFirst().orElseThrow();
        doAnswer(c->new PageImpl<>(List.of(other),c.getArgument(1),1)).when(operations).search(any(),any());operation.getCancelButton().click();
        assertThat(dialog.grid().asSingleSelect().getValue()).isNull();assertThat(spans(dialog)).anyMatch(t->t.contains("удалена")&&t.contains("Выбор снят"));
    }
    @Test void journalRestoresByKeyWhenThePrimaryEventChanges(){
        var original=row(1,"one");var replacement=row(3,"one");var panel=new JournalPanel(operations,state);ui.add(panel);
        panel.showTrace("shared");panel.grid().select(original);state.viewport(DiagnosticsState.ListId.JOURNAL,new DiagnosticsState.Viewport(15,450,27));
        var filter=panel.filter();var sorting=panel.grid().getSortOrder();var back=panel.returnPoint();
        when(operations.locate(eq(filter),any(),eq(original.key()))).thenReturn(Optional.of(new OperationJournal.Position(replacement,20,600)));
        back.run();assertThat(panel.grid().asSingleSelect().getValue()).isSameAs(replacement);assertThat(panel.filter()).isEqualTo(filter);
        assertThat(panel.grid().getSortOrder()).isEqualTo(sorting);assertThat(state.journal().selected()).isEqualTo(original.key());
        assertThat(state.viewport(DiagnosticsState.ListId.JOURNAL).top()).isEqualTo(450);
    }
    @Test void searchPageRequestsStayBoundedAndDoNotFallBackToLocal500Rows(){
        doAnswer(c->{Pageable p=c.getArgument(1);var list=java.util.stream.LongStream.range(p.getOffset(),p.getOffset()+50).mapToObj(n->row(n+1,"op-"+n)).toList();return new PageImpl<>(list,p,610);}).when(operations).search(any(),any());
        var dialog=search();button(dialog,"Далее").click();button(dialog,"Далее").click();
        var pages=org.mockito.ArgumentCaptor.forClass(Pageable.class);verify(operations,times(3)).search(any(),pages.capture());
        assertThat(pages.getAllValues()).extracting(Pageable::getOffset).containsExactly(0L,50L,100L);
        assertThat(pages.getAllValues()).allMatch(p->p.getPageSize()==50);
    }
    @Test void traceReturnUsesPersistedIdAndPreservesDividerFiltersAndViewport(){
        var search=mock(org.ipro.telemetry.core.JournalSearchService.class);
        doAnswer(c->Page.empty(c.getArgument(1))).when(search).search(any(),any());
        var panel=new TracePanel(mock(org.ipro.telemetry.core.JournalQueryService.class),search,null,operations);
        panel.setState(state);panel.setPeriod(state.period().from(),state.period().to(),null);ui.add(panel);
        var grid=walk(panel).filter(com.vaadin.flow.component.grid.Grid.class::isInstance)
                .map(c->(com.vaadin.flow.component.grid.Grid<org.ipro.telemetry.model.OperationLogEntity>)c).findFirst().orElseThrow();
        var original=new org.ipro.telemetry.model.OperationLogEntity();ReflectionTestUtils.setField(original,"id",42L);
        var current=new org.ipro.telemetry.model.OperationLogEntity();ReflectionTestUtils.setField(current,"id",42L);
        grid.select(original);var split=walk(panel).filter(com.vaadin.flow.component.splitlayout.SplitLayout.class::isInstance)
                .map(com.vaadin.flow.component.splitlayout.SplitLayout.class::cast).findFirst().orElseThrow();
        split.setSplitterPosition(47);state.viewport(DiagnosticsState.ListId.TRACE,new DiagnosticsState.Viewport(210,7350,20));
        var back=panel.returnPoint();var saved=state.trace();
        doAnswer(c->new PageImpl<>(List.of(current),c.getArgument(1),1)).when(search).search(any(),any());
        back.run();assertThat(grid.asSingleSelect().getValue()).isSameAs(current);
        assertThat(grid.getDataProvider().getId(original)).isEqualTo(grid.getDataProvider().getId(current));
        assertThat(split.getSplitterPosition()).isEqualTo(47);assertThat(state.trace().viewport()).isEqualTo(saved.viewport());
        assertThat(state.trace().from()).isEqualTo(saved.from());assertThat(state.trace().to()).isEqualTo(saved.to());
        doAnswer(c->Page.empty(c.getArgument(1))).when(search).search(any(),any());back.run();
        assertThat(grid.asSingleSelect().getValue()).isNull();assertThat(spans(panel)).anyMatch(t->t.contains("Выбор снят"));
    }
    private static Stream<Component> walk(Component c){return Stream.concat(Stream.of(c),c.getChildren().flatMap(DiagnosticsSearchTest::walk));}
    private static Button button(Component c,String name){return walk(c).filter(Button.class::isInstance).map(Button.class::cast).filter(b->b.getText().equals(name)).findFirst().orElseThrow();}
    private static List<String> spans(Component c){return walk(c).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).toList();}
}
