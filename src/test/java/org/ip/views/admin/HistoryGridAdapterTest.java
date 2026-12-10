package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.DataProvider;
import com.vaadin.flow.data.provider.QuerySortOrder;
import com.vaadin.flow.data.provider.SortDirection;
import org.ipro.filtergrid.FieldFilter;
import org.ipro.filtergrid.FilterSpecification;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Filter;
import org.ipro.telemetry.api.FieldHistory.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

class HistoryGridAdapterTest {
    @AfterEach void clear(){UI.setCurrent(null);}

    @Test @SuppressWarnings("unchecked") void actualHeaderControlsAndQuickSearchProduceOneServerFilterForFetchAndCount() {
        UI.setCurrent(new UI());var service=mock(FieldHistory.class);when(service.fetch(any(),any())).thenAnswer(c->List.of());
        when(service.count(any())).thenReturn(7L);var grid=new HistoryGridAdapter(service);
        grid.addServerColumn("who","Кто","userId",Row::userId);
        grid.addServerColumn("field","Поле",null,Row::entity);
        grid.addServerColumn("value","Значение",null,Row::recordName);
        grid.addServerColumn("action","Действие","changeType",Row::changeType);
        var user=new TextField();var field=new TextField();var value=new TextField();
        bind(grid,"who",HistoryGridAdapter.TextCriterion.USER_ID,user);
        bind(grid,"field",HistoryGridAdapter.TextCriterion.FIELD_PATH,field);
        bind(grid,"value",HistoryGridAdapter.TextCriterion.VALUE_TEXT,value);
        var actions=new MultiSelectComboBox<FieldHistory.Action>();actions.setItems(FieldHistory.Action.values());
        grid.bindActionFilter("action",control(actions),actions::getValue,actions::setValue);
        grid.build();grid.setCalendarPeriod(LocalDate.of(2026,12,1),LocalDate.of(2026,12,1));
        user.setValue(" alice ");field.setValue("Items.quantity");value.setValue(" 2 ");
        actions.setValue(Set.of(FieldHistory.Action.UPDATE,FieldHistory.Action.DELETE));grid.setQuickSearchTerm("Срочно");
        grid.getGrid().sort(List.of(new GridSortOrder<>(grid.getGrid().getColumnByKey("who"),SortDirection.ASCENDING)));
        grid.getGrid().getDataCommunicator().setInMemorySorting((left,right)->{
            throw new AssertionError("History must not sort a loaded page in memory");
        });
        Query<Row,Void> request=(Query<Row,Void>)grid.getGrid().getDataCommunicator().buildQuery(150,100);
        var counts=new AtomicLong();grid.onCount(counts::set);clearInvocations(service);
        var provider=(DataProvider<Row,Void>)grid.getGrid().getDataProvider();
        provider.fetch(request).toList();
        assertThat(provider.size(new Query<>())).isEqualTo(7);
        var filters=org.mockito.ArgumentCaptor.forClass(Filter.class);var pages=org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(service).fetch(filters.capture(),pages.capture());Filter captured=filters.getValue();
        verify(service).count(eq(captured));verifyNoMoreInteractions(service);
        assertThat(captured.userId()).isEqualTo("alice");assertThat(captured.fieldPath()).isEqualTo("Items.quantity");
        assertThat(captured.valueText()).isEqualTo("2");assertThat(captured.quickText()).isEqualTo("Срочно");
        assertThat(captured.actions()).containsExactlyInAnyOrder(FieldHistory.Action.UPDATE,FieldHistory.Action.DELETE);
        assertThat(captured.from()).isEqualTo(Instant.parse("2026-11-30T21:00:00Z"));
        assertThat(captured.to()).isEqualTo(Instant.parse("2026-12-01T21:00:00Z"));
        assertThat(pages.getValue().getOffset()).isEqualTo(150);assertThat(pages.getValue().getPageSize()).isEqualTo(100);
        assertThat(pages.getValue().getSort().getOrderFor("userId").isAscending()).isTrue();
        assertThat(counts.get()).isEqualTo(7);assertThat(grid.getGrid().getPageSize()).isEqualTo(50);
        assertThat(grid.getGrid().getThemeNames()).contains("compact");
    }

    @Test void largeRangeIsLazyAndUsesExactOffsetsAndTheSameCapturedFilter() {
        UI.setCurrent(new UI());var service=mock(FieldHistory.class);var calls=new ArrayList<Filter>();var pages=new ArrayList<Pageable>();
        when(service.fetch(any(),any())).thenAnswer(c->{
            calls.add(c.getArgument(0));Pageable p=c.getArgument(1);pages.add(p);
            var rows=LongStream.range(p.getOffset()+1,p.getOffset()+p.getPageSize()+1).mapToObj(HistoryGridAdapterTest::row).toList();
            return rows;
        });
        var grid=new HistoryGridAdapter(service);grid.setQuickSearchTerm("initial");
        var stream=grid.getGrid().getDataProvider().fetch(new Query<>(150,450,List.of(),null,null));
        verifyNoInteractions(service);
        var rows=stream.toList();assertThat(rows).hasSize(450);
        assertThat(rows.getFirst().id()).isEqualTo(151);assertThat(rows.getLast().id()).isEqualTo(600);
        assertThat(pages).extracting(Pageable::getPageSize).containsExactly(200,200,50);
        assertThat(pages).extracting(Pageable::getOffset).containsExactly(150L,350L,550L);
        assertThat(calls).allSatisfy(f->assertThat(f.quickText()).isEqualTo("initial"));
        assertThat(calls.getFirst()).isSameAs(calls.getLast());
        clearInvocations(service);
        assertThat(grid.getGrid().getDataProvider().fetch(new Query<>(0,450,List.of(),null,null)).limit(1).toList()).hasSize(1);
        verify(service).fetch(any(),any());
    }

    @Test void emptyAndLastPagesStopAndIdentityDoesNotDependOnLabels() {
        var service=mock(FieldHistory.class);when(service.fetch(any(),any())).thenAnswer(c->{
            Pageable p=c.getArgument(1);return List.of(row(9),row(10));
        });
        var grid=new HistoryGridAdapter(service);var provider=grid.getGrid().getDataProvider();
        assertThat(provider.fetch(new Query<>(8,300,List.of(),null,null)).toList()).extracting(Row::id).containsExactly(9L,10L);
        verify(service).fetch(any(),any());clearInvocations(service);
        assertThat(provider.fetch(new Query<>(0,0,List.of(),null,null)).toList()).isEmpty();verifyNoInteractions(service);
        doAnswer(c->List.of()).when(service).fetch(any(),any());
        assertThat(provider.fetch(new Query<>(2000,300,List.of(),null,null)).toList()).isEmpty();verify(service).fetch(any(),any());
        assertThat(provider.getId(row(9))).isEqualTo(9L);
        assertThat(provider.getId(new Row(9,Instant.now(),"DELETE","Other","changed","other",null,9,"new","renamed",2,true))).isEqualTo(9L);
    }

    @Test void resetClearsSelectionAndConditionsButPreservesTheMoscowPeriod() {
        UI.setCurrent(new UI());var grid=new HistoryGridAdapter(mock(FieldHistory.class));
        grid.addServerColumn("who","Кто","userId",Row::userId);var input=new TextField();bind(grid,"who",HistoryGridAdapter.TextCriterion.USER_ID,input);grid.build();
        var zone=TimeZone.getDefault();
        try {TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            grid.setCalendarPeriod(LocalDate.of(2026,12,1),LocalDate.of(2026,12,1));
        } finally {TimeZone.setDefault(zone);}
        input.setValue("alice");grid.setQuickSearchTerm("needle");grid.getGrid().select(row(1));
        input.setValue("bob");assertThat(grid.getGrid().asSingleSelect().getValue()).isNull();
        var period=grid.filter();grid.resetFilters();
        assertThat(grid.filter().from()).isEqualTo(period.from());assertThat(grid.filter().to()).isEqualTo(period.to());
        assertThat(grid.filter().from()).isEqualTo(Instant.parse("2026-11-30T21:00:00Z"));
        assertThat(grid.filter().userId()).isNull();assertThat(grid.getQuickSearchTerm()).isEmpty();assertThat(input.getValue()).isEmpty();
        input.setValue("x".repeat(101));assertThatThrownBy(grid::filter).isInstanceOf(IllegalArgumentException.class);
        grid.resetFilters();assertThat(grid.filter().userId()).isNull();
        assertThatThrownBy(()->grid.setCalendarPeriod(LocalDate.of(2026,12,2),LocalDate.of(2026,12,1))).isInstanceOf(IllegalArgumentException.class);
        assertThat(grid.filter().from()).isEqualTo(period.from());
    }

    @Test void errorsUnsupportedSortAndUnboundedFetchAreNeverPresentedAsEmptyResults() {
        var service=mock(FieldHistory.class);var grid=new HistoryGridAdapter(service);
        grid.addServerColumn("summary","Что изменено",null,Row::recordName);
        assertThat(grid.getGrid().getColumnByKey("summary").isSortable()).isFalse();
        var provider=grid.getGrid().getDataProvider();
        assertThatThrownBy(()->provider.fetch(new Query<>())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->provider.fetch(new Query<>(0,20,List.of(new QuerySortOrder("summary",SortDirection.ASCENDING)),null,null)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(service);
        when(service.count(any())).thenReturn((long)Integer.MAX_VALUE+1);
        assertThatThrownBy(()->provider.size(new Query<>())).isInstanceOf(IllegalStateException.class).hasMessageContaining("Сузьте период");
        when(service.count(any())).thenThrow(new org.springframework.security.access.AccessDeniedException("denied"));
        assertThatThrownBy(()->provider.size(new Query<>())).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        when(service.fetch(any(),any())).thenThrow(new IllegalStateException("Database unavailable"));
        assertThatThrownBy(()->provider.fetch(new Query<>(0,20,List.of(),null,null)).toList()).hasMessageContaining("Database unavailable");
    }

    static void bind(HistoryGridAdapter grid,String column,HistoryGridAdapter.TextCriterion criterion,TextField input) {
        grid.bindTextFilter(column,criterion,control(input),input::getValue,value->{if(value==null)input.clear();else input.setValue(value);});
    }

    @Test void unregisteredColumnFilterCannotBeSilentlyIgnored() {
        var service=mock(FieldHistory.class);var grid=new HistoryGridAdapter(service);
        grid.addServerColumn("who","Кто","userId",Row::userId);
        grid.addFilter("who","userId",control(new TextField()));
        assertThatThrownBy(()->grid.getGrid().getDataProvider().size(new Query<>())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no server mapping");
        verifyNoInteractions(service);
    }

    @Test void combinedFieldAndValueHeaderSurvivesRestoreAndReset() {
        var grid=new HistoryGridAdapter(mock(FieldHistory.class));
        grid.addServerColumn("summary","Что изменено",null,Row::recordName);
        var field=new TextField();var value=new TextField();
        grid.bindFieldValueFilter("summary",control(new HorizontalLayout(field,value)),field::getValue,
                f->{if(f==null)field.clear();else field.setValue(f);},value::getValue,
                v->{if(v==null)value.clear();else value.setValue(v);});
        grid.build();
        grid.setFilter(new Filter(null,null,null,null,null,Set.of(),null,null,"Items.quantity","2",null,null));
        assertThat(field.getValue()).isEqualTo("Items.quantity");assertThat(value.getValue()).isEqualTo("2");
        assertThat(grid.filter().fieldPath()).isEqualTo("Items.quantity");assertThat(grid.filter().valueText()).isEqualTo("2");
        grid.resetFilters();assertThat(field.getValue()).isEmpty();assertThat(value.getValue()).isEmpty();
        assertThat(grid.filter().fieldPath()).isNull();assertThat(grid.filter().valueText()).isNull();
    }
    @Test void standardTextModesAndVisualGroupsAreCompiledAndResetWithTheirNativeFooter(){
        var service=mock(FieldHistory.class);var grid=new HistoryGridAdapter(service);
        grid.addServerColumn("record","Запись",null,Row::recordName);grid.addServerColumn("summary","Что изменено",null,Row::recordName);
        var input=grid.standardText("record",FieldHistory.MetadataField.RECORD);grid.advanced(new HistoryLabels());grid.build();
        input.getModeSelect().setValue(org.ipro.filtergrid.TextFilter.FilterMode.NOT_CONTAINS);input.getTextField().setValue("needle");
        assertThat(grid.filter().expression()).isEqualTo(new FieldHistory.Condition(FieldHistory.MetadataField.RECORD,FieldHistory.Comparison.NOT_CONTAINS,List.of("needle")));
        grid.setVisualFilter(org.ipro.filtergrid.filter.FilterGroup.or(
            org.ipro.filtergrid.filter.FilterConditionNode.of(new org.ipro.filtergrid.filter.FilterCondition("RECORD_CODE",org.ipro.filtergrid.filter.FilterOperator.EQ,"A",null,org.ipro.filtergrid.filter.FilterDataType.TEXT)),
            org.ipro.filtergrid.filter.FilterConditionNode.of(new org.ipro.filtergrid.filter.FilterCondition("ENTITY_ID",org.ipro.filtergrid.filter.FilterOperator.IN,"1,2",null,org.ipro.filtergrid.filter.FilterDataType.TEXT))));
        assertThat(grid.filter().expression()).isInstanceOf(FieldHistory.Group.class);
        grid.setCalendarPeriod(LocalDate.of(2026,12,1),LocalDate.of(2026,12,4));
        assertThat(grid.filter().expression()).isInstanceOf(FieldHistory.Group.class);
        var period=grid.filter();grid.resetFilters();assertThat(grid.filter().expression()).isNull();assertThat(grid.visualFilter()).isNull();
        assertThat(grid.filter().from()).isEqualTo(period.from());assertThat(grid.filter().to()).isEqualTo(period.to());
        verifyNoInteractions(service);
    }
    @Test void visualDateUsesWholeMoscowDayAndInvalidFieldIsRejectedBeforeMutation(){
        var grid=new HistoryGridAdapter(mock(FieldHistory.class));
        var date=org.ipro.filtergrid.filter.FilterConditionNode.of(new org.ipro.filtergrid.filter.FilterCondition("CHANGED_AT",org.ipro.filtergrid.filter.FilterOperator.EQ,"2026-12-01",null,org.ipro.filtergrid.filter.FilterDataType.DATE));
        grid.setVisualFilter(date);var group=(FieldHistory.Group)grid.filter().expression();
        assertThat(((FieldHistory.Condition)group.children().get(0)).values()).containsExactly("2026-11-30T21:00:00Z");
        assertThat(((FieldHistory.Condition)group.children().get(1)).values()).containsExactly("2026-12-01T21:00:00Z");
        assertThatThrownBy(()->grid.setVisualFilter(org.ipro.filtergrid.filter.FilterConditionNode.of(new org.ipro.filtergrid.filter.FilterCondition("not-a-column",org.ipro.filtergrid.filter.FilterOperator.EQ,"x",null,org.ipro.filtergrid.filter.FilterDataType.TEXT))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(grid.visualFilter()).isEqualTo(date);
    }
    @Test @SuppressWarnings("unchecked") void scopedFieldPickerKeepsTechnicalPathsAndStagesSelectionUntilApply(){
        var ui=new UI();UI.setCurrent(ui);ui.getInternals().setSession(mock(com.vaadin.flow.server.VaadinSession.class,RETURNS_DEEP_STUBS));
        var factory=mock(jakarta.persistence.EntityManagerFactory.class);var model=mock(jakarta.persistence.metamodel.Metamodel.class);
        when(factory.getMetamodel()).thenReturn(model);
        var owner=mock(jakarta.persistence.metamodel.EntityType.class);doReturn(org.ip.model.PrdSpec.class).when(owner).getJavaType();when(owner.getName()).thenReturn("PrdSpec");
        var section=mock(jakarta.persistence.metamodel.EntityType.class);doReturn(org.ip.model.PrdSpecMtr.class).when(section).getJavaType();when(section.getName()).thenReturn("PrdSpecMtr");
        var price=mock(jakarta.persistence.metamodel.EntityType.class);doReturn(org.ip.model.NomenclaturePrice.class).when(price).getJavaType();when(price.getName()).thenReturn("NomenclaturePrice");
        doReturn(Set.of(owner,section,price)).when(model).getEntities();
        var adapter=new HistoryGridAdapter(mock(FieldHistory.class));
        adapter.addServerColumn("entity","Объект","entity",Row::entity);adapter.addServerColumn("summary","Что изменено",null,Row::recordName);
        var entity=new TextField();adapter.bindTextFilter("entity",HistoryGridAdapter.TextCriterion.ENTITY,control(entity),entity::getValue,v->entity.setValue(v==null?"":v));
        adapter.advanced(HistoryLabels.from(factory));adapter.build();adapter.scope(new DiagnosticsState.HistoryRecord("PrdSpec","2"));
        adapter.setQuickSearchTerm("keep");assertThat(adapter.openVisualFilterDialog()).isTrue();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        var outer=(com.vaadin.flow.component.dialog.Dialog)org.springframework.test.util.ReflectionTestUtils.getField(adapter,"pendingDialog");
        var display=(TextField)org.springframework.test.util.ReflectionTestUtils.getField(adapter,"pendingField");
        var choose=components(display).filter(com.vaadin.flow.component.button.Button.class::isInstance).map(com.vaadin.flow.component.button.Button.class::cast).filter(b->b.getText().equals("…")).findFirst().orElseThrow();
        choose.click();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        var picker=components(ui).filter(com.vaadin.flow.component.dialog.Dialog.class::isInstance).map(com.vaadin.flow.component.dialog.Dialog.class::cast)
            .filter(d->d.getHeaderTitle().equals("Выбор изменённого поля")).findFirst().orElseThrow();
        var grid=(com.vaadin.flow.component.grid.Grid<String>)components(picker).filter(com.vaadin.flow.component.grid.Grid.class::isInstance).findFirst().orElseThrow();
        var paths=grid.getDataProvider().fetch(new Query<>()).toList();
        assertThat(paths).contains("codeSpec","PrdSpecMtr.qt").doesNotContain("price","period");
        grid.select("PrdSpecMtr.qt");footer(picker,"Отмена").click();assertThat(display.getValue()).isEmpty();assertThat(adapter.filter().fieldPath()).isNull();
        choose.click();ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();picker=components(ui).filter(com.vaadin.flow.component.dialog.Dialog.class::isInstance).map(com.vaadin.flow.component.dialog.Dialog.class::cast)
            .filter(d->d.getHeaderTitle().equals("Выбор изменённого поля")&&d.isOpened()).findFirst().orElseThrow();
        grid=(com.vaadin.flow.component.grid.Grid<String>)components(picker).filter(com.vaadin.flow.component.grid.Grid.class::isInstance).findFirst().orElseThrow();
        var search=components(picker).filter(TextField.class::isInstance).map(TextField.class::cast).findFirst().orElseThrow();
        search.setValue("PrdSpecMtr.qt");assertThat(grid.getDataProvider().fetch(new Query<>()).toList()).containsExactly("PrdSpecMtr.qt");
        grid.select("PrdSpecMtr.qt");footer(picker,"Выбрать").click();assertThat(display.getValue()).contains("Количество");
        assertThat(adapter.filter().fieldPath()).isNull();assertThat(outer.isOpened()).isTrue();
        footer(outer,"Применить").click();assertThat(adapter.filter().fieldPath()).isEqualTo("PrdSpecMtr.qt");assertThat(adapter.filter().valueText()).isNull();
        assertThat(adapter.filter().quickText()).isEqualTo("keep");assertThat(adapter.filter().entity()).isEqualTo("PrdSpec");
        assertThat(adapter.filter().entityId()).isEqualTo("2");
        adapter.openVisualFilterDialog();display=(TextField)org.springframework.test.util.ReflectionTestUtils.getField(adapter,"pendingField");
        components(display).filter(com.vaadin.flow.component.button.Button.class::isInstance).map(com.vaadin.flow.component.button.Button.class::cast).filter(b->b.getText().equals("×")).findFirst().orElseThrow().click();
        outer=(com.vaadin.flow.component.dialog.Dialog)org.springframework.test.util.ReflectionTestUtils.getField(adapter,"pendingDialog");footer(outer,"Применить").click();
        assertThat(adapter.filter().fieldPath()).isNull();assertThat(adapter.filter().quickText()).isEqualTo("keep");
    }
    private static java.util.stream.Stream<Component> components(Component root){return java.util.stream.Stream.concat(java.util.stream.Stream.of(root),root.getChildren().flatMap(HistoryGridAdapterTest::components));}
    private static com.vaadin.flow.component.button.Button footer(com.vaadin.flow.component.dialog.Dialog dialog,String text){
        var footer=dialog.getFooter().getElement().getChildren().flatMap(e->e.getComponent().map(HistoryGridAdapterTest::components).orElseGet(java.util.stream.Stream::empty));
        return java.util.stream.Stream.concat(components(dialog),footer).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).filter(b->b.getText().equals(text)).findFirst().orElseThrow(()->new AssertionError("Missing button "+text+": "+components(dialog).filter(com.vaadin.flow.component.button.Button.class::isInstance).map(com.vaadin.flow.component.button.Button.class::cast).map(com.vaadin.flow.component.button.Button::getText).toList()));
    }
    static FieldFilter<Row> control(Component component) {
        return new FieldFilter<>() {
            public Component getComponent(){return component;}
            public FilterSpecification<Row> createSpecification(String ignored){throw new AssertionError("History must not compile JPA predicates");}
        };
    }
    private static Row row(long id){return new Row(id,Instant.EPOCH,"UPDATE","Document",Long.toString(id),"user",null,1,null,null,null,true);}
}
