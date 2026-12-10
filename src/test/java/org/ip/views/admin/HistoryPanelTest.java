package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.Query;
import org.ipro.telemetry.api.FieldHistory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class HistoryPanelTest {
    @AfterEach void clear(){UI.setCurrent(null);}
    @Test void linkedAdvancedConditionAppliesAndCancelKeepsTheAppliedValue(){
        var ui=new UI();UI.setCurrent(ui);var panel=new HistoryPanel(mock(FieldHistory.class));var grid=panel.adapter();
        assertThat(grid.openVisualFilterDialog()).isTrue();
        var dialog=(com.vaadin.flow.component.dialog.Dialog)ReflectionTestUtils.getField(grid,"pendingDialog");
        ((TextField)ReflectionTestUtils.getField(grid,"pendingValue")).setValue("Проверено");
        button(dialog,"Применить").click();
        assertThat(grid.filter().valueText()).isEqualTo("Проверено");
        assertThat(grid.getColumnFilter("summary").hasActiveValue()).isTrue();
        UI.setCurrent(ui);grid.openVisualFilterDialog();
        dialog=(com.vaadin.flow.component.dialog.Dialog)ReflectionTestUtils.getField(grid,"pendingDialog");
        ((TextField)ReflectionTestUtils.getField(grid,"pendingValue")).setValue("Черновик");
        button(dialog,"Отмена").click();
        assertThat(grid.filter().valueText()).isEqualTo("Проверено");
        grid.clearVisualFilter();
        assertThat(grid.filter().valueText()).isEqualTo("Проверено");
        grid.getColumnFilter("summary").clearValue();assertThat(grid.filter().valueText()).isNull();
        java.lang.ref.Reference.reachabilityFence(ui); // Vaadin's current-instance reference is weak.
    }
    private static com.vaadin.flow.component.button.Button button(com.vaadin.flow.component.Component root,String label){
        if(root instanceof com.vaadin.flow.component.button.Button b&&b.getText().equals(label))return b;
        return root.getChildren().map(c->button(c,label)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }
    @Test void constructionIsLazyAndUsesCompactStandardFiltersAndNativeAdvancedButton(){
        UI.setCurrent(new UI());var history=mock(FieldHistory.class);var panel=new HistoryPanel(history);
        verifyNoInteractions(history);
        org.ipro.filtergrid.TextFilter<FieldHistory.Row> record=panel.adapter().getColumnFilter("record");
        record.getTextField().setValue("CODE");
        var f=panel.adapter().filter();assertThat(f.expression()).isEqualTo(new FieldHistory.Condition(FieldHistory.MetadataField.RECORD,FieldHistory.Comparison.CONTAINS,List.of("CODE")));
        assertThat(panel.adapter().visualFilterButton().getText()).isEqualTo("Расширенный фильтр");
        assertThat(panel.adapter().isQuickSearchEnabled()).isTrue();
        assertThat(panel.adapter().getColumnFilter("summary").getComponent().isVisible()).isFalse();
        panel.adapter().resetFilters();var reset=panel.adapter().filter();
        assertThat(reset.expression()).isNull();assertThat(record.getTextField().isEmpty()).isTrue();
        assertThat(reset.from()).isEqualTo(f.from());assertThat(reset.to()).isEqualTo(f.to());
        assertThat(panel.grid().getColumns()).hasSize(6);assertThat(panel.grid().getColumnByKey("summary").isSortable()).isFalse();
        verifyNoInteractions(history);
    }
    @Test void realProviderLoadsOneBoundedSummaryBatchAndDoesNotReadDetails(){
        UI.setCurrent(new UI());var history=mock(FieldHistory.class);var row=row(1);
        when(history.count(any())).thenReturn(1L);when(history.fetch(any(),any())).thenReturn(List.of(row));
        when(history.summaries(List.of(1L))).thenReturn(Map.of(1L,summary(1)));
        var panel=new HistoryPanel(history);var provider=panel.grid().getDataProvider();
        assertThat(provider.size(new Query<>())).isEqualTo(1);
        assertThat(provider.fetch(new Query<>(0,50,List.of(),null,null)).toList()).containsExactly(row);
        verify(history).count(any());verify(history).fetch(any(),any());verify(history).summaries(List.of(1L));verifyNoMoreInteractions(history);
        String label=ReflectionTestUtils.invokeMethod(panel,"summaryLabel",row);
        assertThat(label).contains("name").doesNotContain("old","new","null");
        assertThat(panel.statusText()).isEmpty();assertThat(HistoryPanel.recordLabel(row)).contains("CODE","Historic");
    }
    @Test void failureIsVisibleAndCannotBeOverwrittenByFollowingFetchUntilRefresh(){
        UI.setCurrent(new UI());var history=mock(FieldHistory.class);var panel=new HistoryPanel(history);
        when(history.count(any())).thenThrow(new IllegalStateException("private SQL"));
        var provider=panel.grid().getDataProvider();assertThat(provider.size(new Query<>())).isZero();
        assertThat(panel.statusText()).contains("Не удалось").doesNotContain("private SQL");
        assertThat(provider.fetch(new Query<>(0,50,List.of(),null,null)).toList()).isEmpty();verify(history,never()).fetch(any(),any());
        doReturn(0L).when(history).count(any());panel.refresh();assertThat(provider.size(new Query<>())).isZero();
        assertThat(panel.statusText()).contains("совпадений нет");
    }
    @Test void selectionReadsOneSnapshotAndExpandReturnAndFiltersDoNotReadAgain(){
        UI.setCurrent(new UI());var history=mock(FieldHistory.class);var row=row(1);
        when(history.details(1)).thenReturn(java.util.Optional.of(new FieldHistory.Details(row,"[{\"field\":\"name\",\"old\":\"A\",\"new\":\"B\"}]")));
        var panel=new HistoryPanel(history);panel.grid().select(row);
        panel.inspector().setExpanded(true);panel.inspector().filter("before").getTextField().setValue("A");panel.inspector().setExpanded(false);
        verify(history).details(1);verifyNoMoreInteractions(history);
    }
    @Test void discardedOldRangeCannotPopulateCurrentSummaryCache(){
        var history=mock(FieldHistory.class);var adapter=new HistoryGridAdapter(history);adapter.withSummaries();
        var old=adapter.getGrid().getDataProvider().fetch(new Query<>(0,50,List.of(),null,null));
        adapter.setQuickSearchTerm("new");assertThat(old.toList()).isEmpty();verifyNoInteractions(history);
        when(history.fetch(any(),any())).thenAnswer(c->{adapter.setQuickSearchTerm("newer");return List.of(row(1));});
        assertThat(adapter.getGrid().getDataProvider().fetch(new Query<>(0,50,List.of(),null,null)).toList()).isEmpty();
        verify(history,never()).summaries(any());assertThat(adapter.summary(1)).isNull();
    }
    @Test void summariesAreBatchedAndCacheIsBoundedAcrossScrolling(){
        var history=mock(FieldHistory.class);var adapter=new HistoryGridAdapter(history);adapter.withSummaries();
        when(history.fetch(any(),any())).thenAnswer(c->{org.springframework.data.domain.Pageable p=c.getArgument(1);
            return LongStream.rangeClosed(p.getOffset()+1,p.getOffset()+p.getPageSize()).mapToObj(HistoryPanelTest::row).toList();});
        when(history.summaries(any())).thenAnswer(c->{List<Long> ids=c.getArgument(0);assertThat(ids).hasSizeLessThanOrEqualTo(200);
            var map=new java.util.LinkedHashMap<Long,FieldHistory.Summary>();ids.forEach(id->map.put(id,summary(id)));return Map.copyOf(map);});
        assertThat(adapter.getGrid().getDataProvider().fetch(new Query<>(0,1000,List.of(),null,null)).count()).isEqualTo(1000);
        verify(history,times(5)).fetch(any(),any());verify(history,times(5)).summaries(any());verify(history,never()).count(any());
        assertThat(adapter.summary(1)).isNull();assertThat(adapter.summary(1000)).isNotNull();
        adapter.refreshAll();assertThat(adapter.summary(1000)).isNull();
    }
    @Test void sectionSummariesShowSeparateCountsAndKeepLegacyFallbackWithoutOldNewValues(){
        var summary=org.ipro.telemetry.api.FieldHistoryDetailsReader.summarize(1,2,"""
            [{"field":"PrdSpecMtr","added":1,"removed":0,"changed":2,"rows":[]},
             {"field":"PrdSpecOper","added":0,"removed":1,"changed":0,"rows":[]}]
            """);
        String text=HistoryPanel.summaryText("PrdSpec",summary,new HistoryLabels());
        assertThat(text).contains("PrdSpecMtr: добавлено: 1, изменено: 2","PrdSpecOper: удалено: 1");
        assertThat(text).doesNotContain("добавлено: 0","null","изменено: 3");
        var old=new FieldHistory.Summary(1,summary.state(),List.of(),summary.rows(),Set.of());
        assertThat(HistoryPanel.summaryText("PrdSpec",old,new HistoryLabels())).contains("добавлено: 1","удалено: 1","изменено: 2");
        var unknown=org.ipro.telemetry.api.FieldHistoryDetailsReader.summarize(1,null,"[{\"field\":\"legacy\",\"rows\":[]}]");
        assertThat(HistoryPanel.summaryText("PrdSpec",unknown,new HistoryLabels())).contains("число строк неизвестно").doesNotContain("строк: 0");
        var huge=new FieldHistory.Summary(1,summary.state(),java.util.Collections.nCopies(12,"я".repeat(128)),summary.rows(),Set.of(),
            java.util.Collections.nCopies(12,summary.sections().get(0)));
        assertThat(HistoryPanel.summaryText("PrdSpec",huge,new HistoryLabels())).hasSizeLessThanOrEqualTo(1024).endsWith("сводка сокращена");
    }
    private static FieldHistory.Row row(long id){return new FieldHistory.Row(id,Instant.EPOCH,"UPDATE","Document",Long.toString(id),"alice",null,1,"CODE","Historic",2,true);}
    private static FieldHistory.Summary summary(long id){return new FieldHistory.Summary(id,FieldHistory.SummaryState.READABLE,List.of("name"),new FieldHistory.RowCounts(0L,0L,0L,0L,0L,0L),Set.of());}
}
