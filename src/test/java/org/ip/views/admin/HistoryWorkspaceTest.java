package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.time.Instant;
import java.util.Optional;
import com.vaadin.flow.component.UI;
import org.ipro.filtergrid.TextFilter;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.OperationJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HistoryWorkspaceTest {
    @AfterEach void clear(){UI.setCurrent(null);}
    private static FieldHistory.Row row(long id){return new FieldHistory.Row(id,Instant.parse("2026-12-01T10:00:00Z"),"UPDATE","Document","17","alice",null,1,"OLD","Saved name",2,true);}
    @Test @SuppressWarnings({"rawtypes","unchecked"}) void returningFromARecordUsesWorkspaceActivationWithoutAttach(){
        var ui=new UI();UI.setCurrent(ui);var history=mock(FieldHistory.class);var row=row(1);
        when(history.details(1)).thenReturn(Optional.of(new FieldHistory.Details(row,"[]")));
        var routes=mock(org.ipro.form.link.FormRouteCatalog.class);var opener=mock(org.ipro.form.link.FormRouteOpener.class);var published=mock(org.ipro.form.link.PublishedFormRoute.class);
        when(published.entityClass()).thenAnswer(c->HistoryNavigationTest.Document.class);when(published.entityKey()).thenReturn("documents");when(routes.all()).thenReturn(java.util.List.of(published));
        var address=org.ipro.form.link.FormRoute.record("documents",17);when(opener.open(address)).thenReturn(new org.ipro.form.link.OpenResult.Opened(address));
        var workspace=new HistoryWorkspace(history,new DiagnosticsState(),new HistoryLabels(),new HistoryNavigation(mock(OperationJournal.class),routes,opener,0,null));
        var gateway=mock(org.ipro.form.spi.WorkspaceGateway.class);when(gateway.activeEntryId()).thenReturn("diagnostics");workspace.bindWorkspace(gateway);
        var listener=org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);verify(gateway).addActiveEntryListener(listener.capture());
        workspace.general().grid().select(row);var captured=workspace.general().position();
        when(history.locate(captured.filter(),captured.sort(),1,0)).thenReturn(Optional.of(new FieldHistory.Position(row,0,1)));
        button(workspace.general().inspector(),"Открыть запись").click();listener.getValue().accept("another-tab");verify(history,never()).locate(any(),any(),anyLong(),anyInt());
        listener.getValue().accept("diagnostics");verify(history).locate(captured.filter(),captured.sort(),1,0);
        java.lang.ref.Reference.reachabilityFence(ui);
    }
    private static com.vaadin.flow.component.button.Button button(com.vaadin.flow.component.Component root,String label){
        if(root instanceof com.vaadin.flow.component.button.Button b&&b.getText().equals(label))return b;
        return root.getChildren().map(c->button(c,label)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }
    @Test void laneOpensEntireRecordAndReturnRestoresIndependentFiltersAndDetails(){
        var ui=new UI();UI.setCurrent(ui);var history=mock(FieldHistory.class);var row=row(1);
        when(history.details(anyLong())).thenAnswer(c->Optional.of(new FieldHistory.Details(row(c.getArgument(0)),"[{\"field\":\"name\",\"old\":\"before\",\"new\":\"after\"}]")));
        when(history.range("Document","17")).thenReturn(Optional.of(new FieldHistory.Range(row.changedAt().minusSeconds(99999),row.changedAt(),3)));
        var shared=new DiagnosticsState();var workspace=new HistoryWorkspace(history,shared,new HistoryLabels(),new HistoryNavigation(mock(OperationJournal.class),null,null,0,null));
        var general=workspace.general();TextFilter<FieldHistory.Row> name=general.adapter().getColumnFilter("record");name.getTextField().setValue("OLD");
        general.adapter().setQuickSearchTerm("before");general.grid().select(row);general.inspector().filter("before").getTextField().setValue("before");general.inspector().setExpanded(true);
        var captured=general.position();when(history.locate(eq(captured.filter()),eq(captured.sort()),eq(1L),eq(0))).thenReturn(Optional.of(new FieldHistory.Position(row,25,100)));
        workspace.openTimeline(row);var lane=workspace.lane();var all=lane.adapter().filter();
        assertThat(all.entity()).isEqualTo("Document");assertThat(all.entityId()).isEqualTo("17");assertThat(all.from()).isNull();assertThat(all.to()).isNull();assertThat(all.quickText()).isNull();
        assertThat(lane.adapter().getColumnFilter("entity").hasActiveValue()).isFalse();
        var from=(com.vaadin.flow.component.datepicker.DatePicker)org.springframework.test.util.ReflectionTestUtils.getField(workspace,"from");
        var to=(com.vaadin.flow.component.datepicker.DatePicker)org.springframework.test.util.ReflectionTestUtils.getField(workspace,"to");
        assertThat(from.getI18n().getDateFormats()).containsExactly("dd.MM.yyyy");
        from.setValue(java.time.LocalDate.of(2026,12,1));to.setValue(java.time.LocalDate.of(2026,12,2));button(workspace,"Применить").click();
        assertThat(lane.adapter().filter().from()).isEqualTo(Instant.parse("2026-11-30T21:00:00Z"));
        assertThat(lane.adapter().filter().to()).isEqualTo(Instant.parse("2026-12-02T21:00:00Z"));
        lane.adapter().setQuickSearchTerm("preserve");button(workspace,"Очистить период").click();
        assertThat(from.isEmpty()).isTrue();assertThat(to.isEmpty()).isTrue();
        assertThat(lane.adapter().filter().from()).isNull();assertThat(lane.adapter().filter().to()).isNull();
        assertThat(lane.adapter().filter().quickText()).isEqualTo("preserve");assertThat(lane.adapter().filter().entityId()).isEqualTo("17");
        lane.adapter().resetFilters();assertThat(lane.adapter().filter().entityId()).isEqualTo("17");
        lane.period(Instant.EPOCH,Instant.EPOCH.plusSeconds(86400));assertThat(shared.period()).isEqualTo(captured.sharedPeriod());
        assertThat(lane.adapter().getColumnFilter("entity").hasActiveValue()).isFalse();
        // Simulate another diagnostics page changing shared period and refreshing the hidden list.
        name.getTextField().clear();general.adapter().setQuickSearchTerm("different");general.refresh();
        workspace.closeTimeline();
        assertThat(general.adapter().filter()).isEqualTo(captured.filter());assertThat(name.getTextField().getValue()).isEqualTo("OLD");
        assertThat(general.inspector().filter("before").getTextField().getValue()).isEqualTo("before");assertThat(general.inspector().expanded()).isTrue();
        verify(history,times(2)).details(1); // initial list and independent lane; return uses saved details.
        java.lang.ref.Reference.reachabilityFence(ui);
    }
    @Test void contextualLaneKeepsTheExactKeyAndSavedDetailsAcrossOperationReturn(){
        var ui=new UI();UI.setCurrent(ui);var history=mock(FieldHistory.class);var navigation=mock(HistoryNavigation.class);
        var row=new FieldHistory.Row(5,Instant.EPOCH,"UPDATE","Document","17","alice",null,1,"OLD","Saved name",2,true,"op","instance","run");
        when(history.fetch(any(),any())).thenReturn(java.util.List.of(row));
        when(history.details(5)).thenReturn(Optional.of(new FieldHistory.Details(row,"[]")));
        var workspace=new HistoryWorkspace(history,new DiagnosticsState(),new HistoryLabels(),navigation);
        workspace.openRecord(new DiagnosticsState.HistoryRecord("Document","17"));
        var lane=workspace.lane();lane.adapter().setQuickSearchTerm("saved");lane.grid().select(row);
        lane.inspector().setExpanded(true);var before=lane.position();
        when(history.locate(before.filter(),before.sort(),5,0)).thenReturn(Optional.of(new FieldHistory.Position(row,0,1)));
        // The real operation dialog uses this same callback when it closes.
        var restore=org.mockito.ArgumentCaptor.forClass(Runnable.class);
        button(lane.inspector(),"Операция").click();verify(navigation).operation(eq(row),restore.capture());
        lane.adapter().setQuickSearchTerm("changed while away");restore.getValue().run();
        assertThat(lane.adapter().filter()).isEqualTo(before.filter());assertThat(lane.inspector().expanded()).isTrue();
        verify(history,times(2)).details(5);workspace.closeTimeline();assertThat(workspace.general().isVisible()).isFalse();
        lane.adapter().resetFilters();assertThat(lane.adapter().filter().entity()).isEqualTo("Document");
        assertThat(lane.adapter().filter().entityId()).isEqualTo("17");
        button(workspace,"Очистить период").click();assertThat(lane.adapter().filter().from()).isNull();
        java.lang.ref.Reference.reachabilityFence(ui);
    }
    @Test void failedContextLookupIsAnErrorRatherThanAnEmptyHistory(){
        var ui=new UI();UI.setCurrent(ui);var history=mock(FieldHistory.class);
        when(history.range(anyString(),anyString())).thenThrow(new IllegalStateException("private SQL"));
        when(history.fetch(any(),any())).thenThrow(new org.springframework.security.access.AccessDeniedException("denied"));
        var workspace=new HistoryWorkspace(history,new DiagnosticsState(),new HistoryLabels(),mock(HistoryNavigation.class));
        workspace.openRecord(new DiagnosticsState.HistoryRecord("Document","17"));
        assertThat(workspace.lane().statusText()).contains("Недостаточно прав").doesNotContain("private SQL");
        assertThat(workspace.lane().grid().asSingleSelect().getValue()).isNull();verify(history,never()).details(anyLong());
        java.lang.ref.Reference.reachabilityFence(ui);
    }
    @Test void deletedSelectionIsExplainedOnReturnAndNeighboursUseServerOrder(){
        var ui=new UI();UI.setCurrent(ui);var history=mock(FieldHistory.class);var first=row(1);var next=row(2);
        when(history.details(anyLong())).thenAnswer(c->Optional.of(new FieldHistory.Details(row(c.getArgument(0)),"[]")));
        var panel=new HistoryPanel(history);panel.grid().select(first);var captured=panel.position();var back=panel.returnPoint();
        when(history.locate(any(),any(),eq(1L),eq(1))).thenReturn(Optional.of(new FieldHistory.Position(next,50,100)));
        panel.adjacent(1);assertThat(panel.grid().asSingleSelect().getValue().id()).isEqualTo(2);
        when(history.locate(eq(captured.filter()),eq(captured.sort()),eq(1L),eq(0))).thenReturn(Optional.empty());back.run();
        assertThat(panel.grid().asSingleSelect().getValue()).isNull();assertThat(panel.statusText()).contains("удалено");
        java.lang.ref.Reference.reachabilityFence(ui);
    }
}
