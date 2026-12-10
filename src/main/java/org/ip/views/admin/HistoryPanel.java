package org.ip.views.admin;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.data.value.ValueChangeMode;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistoryDetails;
import org.ipro.telemetry.api.FieldHistoryDetailsReader;
import org.ipro.filtergrid.ComboBoxFilter;

/** Administrator history: server selection and batch summaries; saved details only on explicit action. */
final class HistoryPanel extends VerticalLayout {
    private final FieldHistory history;
    private final DiagnosticsState state;
    private final HistoryLabels labels;
    private final HistoryGridAdapter table;
    private final Span total=new Span(),status=new Span();
    private final Button refreshButton=new Button("Обновить",e->refresh());
    private final HorizontalLayout toolbar=new HorizontalLayout();
    private final ComboBoxFilter<FieldHistory.Row,String> userFilter=new ComboBoxFilter<>("Все"),entityFilter=new ComboBoxFilter<>("Все");
    private final ComboBox<String> user=userFilter.getComponent(),entity=entityFilter.getComponent();
    private final ComboBoxFilter<FieldHistory.Row,FieldHistory.Action> actionFilter=new ComboBoxFilter<>("Все");
    private final ComboBox<FieldHistory.Action> actions=actionFilter.getComponent();
    private final HistoryDetailsPanel inspector;
    private final SplitLayout split=new SplitLayout();
    private final VerticalLayout master=new VerticalLayout();
    private FieldHistory.Row selected;
    private FieldHistory.Details savedDetails;
    private boolean narrow;
    private double divider=58,verticalDivider=40;
    private DiagnosticsState.Viewport viewport=DiagnosticsState.Viewport.START;
    private DiagnosticsState.HistoryRecord recordScope;
    private final Button record=new Button("Открыть запись"),timeline=new Button("Вся история записи"),operation=new Button("Операция"),previous=new Button("Предыдущее"),next=new Button("Следующее");
    private java.util.function.Consumer<FieldHistory.Row> onTimeline=row->{};
    private java.util.function.BiConsumer<FieldHistory.Row,Runnable> onOperation=(row,back)->{},onRecord=(row,back)->{};
    HistoryPanel(FieldHistory history){this(history,new DiagnosticsState(),new HistoryLabels());}
    HistoryPanel(FieldHistory history,DiagnosticsState state,HistoryLabels labels){
        this.history=history;this.state=state;this.labels=labels;this.table=new HistoryGridAdapter(history);
        this.inspector=new HistoryDetailsPanel(labels);
        for(var button:List.of(record,timeline,operation,previous,next))button.addThemeVariants(com.vaadin.flow.component.button.ButtonVariant.LUMO_SMALL,com.vaadin.flow.component.button.ButtonVariant.LUMO_TERTIARY);
        inspector.navigation(record,timeline,operation,previous,next);updateActions();
        previous.setText("←");previous.getElement().setAttribute("aria-label","Предыдущее событие");previous.setTooltipText("Предыдущее событие");
        next.setText("→");next.getElement().setAttribute("aria-label","Следующее событие");next.setTooltipText("Следующее событие");
        timeline.addClickListener(e->{if(selected!=null)onTimeline.accept(selected);});
        operation.addClickListener(e->{if(selected!=null)onOperation.accept(selected,returnPoint());});
        record.addClickListener(e->{if(selected!=null)onRecord.accept(selected,returnPoint());});
        previous.addClickListener(e->adjacent(-1));next.addClickListener(e->adjacent(1));
        setSizeFull();setPadding(false);setSpacing(false);addClassName("tl-history");table.addClassName("tl-history-grid");table.setSizeFull();table.withSummaries();
        table.onCount(count->total.setText(count+" событий"));
        status.getElement().setAttribute("role","status");
        table.onLoad(load->{
            if(load==HistoryGridAdapter.LoadState.ERROR)return;
            status.getStyle().remove("color");
            status.setText(switch(load){case LOADING->"Загрузка истории…";case EMPTY->"В выбранном периоде совпадений нет.";default->"";});
        });
        table.onFailure(failure->{
            table.getGrid().deselectAll();total.setText("");status.getStyle().set("color","var(--lumo-error-text-color)");
            status.setText(failure instanceof org.springframework.security.access.AccessDeniedException
                ?"Недостаточно прав для просмотра истории.":"Не удалось загрузить историю. Повторите обновление.");
        });
        table.addServerColumn("when","Когда","changedAt",r->TelemetryUi.formatTime(r.changedAt())).setAutoWidth(false).setWidth("145px").setFlexGrow(0);
        table.addServerColumn("who","Кто","userId",FieldHistory.Row::userId).setAutoWidth(false).setWidth("75px");
        table.addServerColumn("action","Действие","changeType",r->actionName(r.changeType())).setAutoWidth(false).setWidth("80px");
        table.addServerColumn("entity","Объект","entity",r->labels.entity(r.entity())).setAutoWidth(false).setWidth("100px");
        table.addServerColumn("record","Запись",null,HistoryPanel::recordLabel).setAutoWidth(false).setWidth("150px");
        table.addServerColumn("summary","Что изменено",null,this::summaryLabel).setAutoWidth(false).setWidth("160px");
        user.setPlaceholder("Все");user.setClearButtonVisible(true);user.setWidthFull();
        user.setItems(query->options(FieldHistory.Option.USER_ID,query.getFilter().orElse(""),Set.of(),query.getOffset(),query.getLimit()).stream());
        entity.setPlaceholder("Все");entity.setClearButtonVisible(true);entity.setWidthFull();entity.setItemLabelGenerator(labels::entity);
        entity.setItems(query->{String term=query.getFilter().orElse("");return options(FieldHistory.Option.ENTITY,term,labels.matchingEntities(term),query.getOffset(),query.getLimit()).stream();});
        table.bindTextFilter("who",HistoryGridAdapter.TextCriterion.USER_ID,userFilter,user::getValue,v->set(user,v));
        table.bindTextFilter("entity",HistoryGridAdapter.TextCriterion.ENTITY,entityFilter,entity::getValue,v->set(entity,v));
        actions.setItems(FieldHistory.Action.values());actions.setItemLabelGenerator(a->actionName(a.name()));actions.setPlaceholder("Все");actions.setWidthFull();
        table.bindActionFilter("action",actionFilter,()->actions.getValue()==null?Set.of():Set.of(actions.getValue()),v->{
            if(v.size()>1)throw new IllegalArgumentException("Несколько действий задаются в расширенном фильтре");
            if(v.isEmpty())actions.clear();else actions.setValue(v.iterator().next());});
        table.standardText("record",FieldHistory.MetadataField.RECORD);
        table.advanced(labels);
        table.build();
        DiagnosticsViewport.track(table.getGrid(),v->viewport=v);
        table.getQuickSearchField().setPlaceholder("Код, имя, поле, сохранённое значение");table.getQuickSearchField().setValueChangeMode(ValueChangeMode.LAZY);
        table.getQuickSearchField().setValueChangeTimeout(800);
        table.getGrid().addSelectionListener(e->{
            var row=e.getFirstSelectedItem().orElse(null);
            if(row==null){selected=null;savedDetails=null;inspector.empty();updateActions();return;}
            if(selected==null||selected.id()!=row.id())openDetails(row);
        });
        table.getGrid().addItemDoubleClickListener(e->{table.getGrid().select(e.getItem());inspector.setExpanded(true);});
        refreshButton.addThemeVariants(com.vaadin.flow.component.button.ButtonVariant.LUMO_SMALL,com.vaadin.flow.component.button.ButtonVariant.LUMO_TERTIARY);
        total.addClassName("tl-history-meta");
        toolbar.add(refreshButton,total);toolbar.setWrap(true);toolbar.setAlignItems(Alignment.CENTER);toolbar.addClassName("tl-history-toolbar");
        table.getQuickSearchField().setPrefixComponent(total);
        var filterButton=new Button("Фильтр",e->table.openVisualFilterDialog());filterButton.setAriaLabel("Расширенный фильтр");filterButton.setTooltipText("Расширенный фильтр");
        filterButton.addThemeVariants(com.vaadin.flow.component.button.ButtonVariant.LUMO_SMALL,com.vaadin.flow.component.button.ButtonVariant.LUMO_TERTIARY);
        table.getQuickSearchField().setSuffixComponent(filterButton);table.setVisualFilterButtonVisible(false);
        master.setSizeFull();master.setPadding(false);master.setSpacing(false);master.add(toolbar,status,table);master.setFlexGrow(1,table);
        split.addToPrimary(master);split.addToSecondary(inspector);split.setSizeFull();split.setSplitterPosition(divider);split.addClassName("tl-history-split");
        split.addSplitterDragEndListener(e->{if(!inspector.expanded()){if(narrow)verticalDivider=split.getSplitterPosition();else divider=split.getSplitterPosition();}});
        inspector.onExpand(expanded->{
            if(expanded){if(narrow)verticalDivider=split.getSplitterPosition();else divider=split.getSplitterPosition();}
            master.setVisible(!expanded);split.getElement().getClassList().set("tl-history-expanded",expanded);
            split.setSplitterPosition(expanded?0:narrow?verticalDivider:divider);
            inspector.restoreViewport();if(!expanded)DiagnosticsViewport.restore(table.getGrid(),viewport);
        });
        inspector.onRetry(()->{if(selected!=null)openDetails(selected);});
        split.getElement().addEventListener("history-width",e->setNarrow(e.getEventData().path("event.detail.narrow").asBoolean()))
            .addEventData("event.detail.narrow");
        addAttachListener(e->getElement().executeJs("""
            if(this.__historyResize)return;
            const split=this.querySelector('vaadin-split-layout');let previous;
            this.__historyResize=new ResizeObserver(entries=>{const width=entries[0].contentRect.width;if(!width)return;
              const narrow=width<1000;if(narrow!==previous){previous=narrow;split.dispatchEvent(new CustomEvent('history-width',{detail:{narrow}}));}});
            this.__historyResize.observe(this);
            """));
        addDetachListener(e->getElement().executeJs("if(this.__historyResize){this.__historyResize.disconnect();delete this.__historyResize;}"));
        add(split);setFlexGrow(1,split);refresh();
    }
    private List<String> options(FieldHistory.Option option,String text,Set<String> matches,int offset,int limit){
        try{return history.options(option,text,matches,offset,Math.min(limit,200));}
        catch(RuntimeException failure){status.setText("Не удалось загрузить варианты фильтра. Повторите поиск.");return List.of();}
    }
    void refresh(){if(recordScope==null){var p=state.period();table.setPeriod(p.from(),p.to());}else table.refreshAll();}
    void periodActions(HorizontalLayout actions){actions.add(refreshButton);toolbar.setVisible(false);}
    Grid<FieldHistory.Row> grid(){return table.getGrid();}
    HistoryGridAdapter adapter(){return table;}
    String statusText(){return status.getText();}
    void showNotice(String text){status.setText(text);}
    void scope(DiagnosticsState.HistoryRecord key){recordScope=key;table.scope(key);table.setPeriod(null,null);timeline.setVisible(false);grid().getColumnByKey("entity").setVisible(false);}
    void period(java.time.Instant from,java.time.Instant to){table.setPeriod(from,to);}
    void allowRecordOpening(boolean allowed){record.setVisible(allowed);}
    void navigation(java.util.function.Consumer<FieldHistory.Row> timeline,
                    java.util.function.BiConsumer<FieldHistory.Row,Runnable> operation,
                    java.util.function.BiConsumer<FieldHistory.Row,Runnable> record){onTimeline=timeline;onOperation=operation;onRecord=record;}
    private void updateActions(){boolean active=selected!=null;record.setEnabled(active);timeline.setEnabled(active);previous.setEnabled(active);next.setEnabled(active);
        operation.setEnabled(active&&(selected.operationId()!=null||selected.traceId()!=null));}
    DiagnosticsState.HistoryPosition position(){return new DiagnosticsState.HistoryPosition(table.filter(),table.sorting(),selected==null?null:selected.id(),viewport,divider,verticalDivider,inspector.capture(),recordScope,table.captureControls(),savedDetails,state.period());}
    Runnable returnPoint(){var position=position();return ()->restore(position);}
    private void restore(DiagnosticsState.HistoryPosition position){
        try{
            if(recordScope==null)state.period(position.sharedPeriod());
            table.restoreControls(position.controls());
            if(position.selectedId()!=null){var found=history.locate(position.filter(),position.sort(),position.selectedId(),0);
                if(found.isEmpty()){grid().deselectAll();inspector.empty();table.refreshAll();status.setText("Выбранное событие удалено или больше не входит в сохранённую выборку. Выбор снят.");}
                else {var row=found.get().row();if(position.savedDetails()!=null){savedDetails=position.savedDetails();inspector.show(savedDetails);}else openDetails(row);selected=row;grid().getDataProvider().refreshItem(selected);grid().select(selected);inspector.restore(position.details());}
            }
            divider=position.divider();verticalDivider=position.verticalDivider();viewport=position.viewport();
            split.setSplitterPosition(inspector.expanded()?0:narrow?verticalDivider:divider);DiagnosticsViewport.restore(grid(),viewport);updateActions();
        }catch(UnsupportedOperationException unsupported){DiagnosticsViewport.restore(grid(),position.viewport());}
        catch(RuntimeException failure){status.setText("Не удалось восстановить выбранное событие. Повторите обновление.");}
    }
    void adjacent(int direction){
        if(selected==null)return;
        try{var found=history.locate(table.filter(),table.sorting(),selected.id(),direction);
            if(found.isEmpty()){
                if(history.locate(table.filter(),table.sorting(),selected.id(),0).isEmpty()){grid().deselectAll();status.setText("Событие удалено или больше не входит в выборку.");}
                else status.setText(direction<0?"Это первое событие выборки.":"Это последнее событие выборки.");return;
            }
            var position=found.get();grid().select(position.row());grid().scrollToIndex(Math.toIntExact(position.index()));
        }catch(RuntimeException failure){status.setText("Не удалось перейти к соседнему событию. Повторите обновление.");}
    }
    static String recordLabel(FieldHistory.Row row){
        if(row.historicalNameAvailable()||row.historicalCodeAvailable())return (row.recordCode()==null?"":row.recordCode()+" · ")+(row.recordName()==null?"":row.recordName());
        return row.entity()+" #"+row.entityId()+" · историческое наименование не записано";
    }
    private String summaryLabel(FieldHistory.Row row){
        var summary=table.summary(row.id());if(summary==null)return "Сводка не загружена";
        if(summary.state()!=FieldHistory.SummaryState.READABLE)return switch(summary.state()){
            case MISSING->"Событие удалено";case ABSENT->"Подробности не записаны";case UNREADABLE->"Подробности не читаются";
            case UNSUPPORTED_VERSION->"Версия подробностей не поддерживается";default->"";};
        return summaryText(row.entity(),summary,labels);
    }
    /** Bounded presentation of saved counters; section totals are never added to the overall total. */
    static String summaryText(String entity,FieldHistory.Summary summary,HistoryLabels labels){
        var parts=new ArrayList<String>();
        Set<String> sectionPaths=summary.sections().stream().map(FieldHistory.SectionSummary::path).collect(java.util.stream.Collectors.toSet());
        summary.fields().stream().filter(path->!sectionPaths.contains(path)).forEach(path->parts.add(shortLabel(labels.field(entity,path))));
        if(summary.sections().isEmpty())counts(parts,summary.rows());
        else for(var section:summary.sections()){
            var detail=new ArrayList<String>();counts(detail,section.rows());
            if(detail.isEmpty())detail.add(section.rows().total()==null?"число строк неизвестно":"строк: "+section.rows().total());
            if(section.notices().contains(FieldHistory.SummaryNotice.ROWS_OMITTED))detail.add("строки сокращены");
            parts.add(shortLabel(labels.section(entity,section.path()))+": "+String.join(", ",detail));
        }
        if(parts.isEmpty())parts.add("Изменения не записаны");
        if(summary.notices().contains(FieldHistory.SummaryNotice.CAPTURE_UNKNOWN))parts.add("полнота неизвестна");
        if(summary.notices().stream().anyMatch(n->n!=FieldHistory.SummaryNotice.CAPTURE_UNKNOWN))parts.add("сокращено");
        String text=String.join(" · ",parts);
        return text.length()<=1024?text:clip(text,1000)+" · сводка сокращена";
    }
    private static void counts(List<String> parts,FieldHistory.RowCounts counts){
        counter(parts,"добавлено",counts.added());counter(parts,"удалено",counts.removed());counter(parts,"изменено",counts.changed());
    }
    private static String shortLabel(String value){return value.length()<=80?value:clip(value,80);}
    private static String clip(String value,int limit){int end=limit-1;if(Character.isHighSurrogate(value.charAt(end-1)))end--;return value.substring(0,end)+"…";}
    private static void counter(List<String> parts,String name,Long count){if(count!=null&&count>0)parts.add(name+": "+count);}
    void openDetails(FieldHistory.Row row){
        selected=row;savedDetails=null;inspector.loading(row);
        try{var saved=history.details(row.id());if(saved.isEmpty()){selected=null;inspector.unavailable(row,false,false);}else{savedDetails=saved.get();selected=saved.get().row();inspector.show(saved.get());}}
        catch(RuntimeException failure){inspector.unavailable(row,true,failure instanceof org.springframework.security.access.AccessDeniedException);}
        updateActions();
    }
    private void setNarrow(boolean value){
        if(narrow==value)return;narrow=value;split.setOrientation(narrow?SplitLayout.Orientation.VERTICAL:SplitLayout.Orientation.HORIZONTAL);
        split.setSplitterPosition(inspector.expanded()?0:narrow?verticalDivider:divider);
    }
    HistoryDetailsPanel inspector(){return inspector;}
    private record FieldDiff(String field,String oldValue,String newValue) { }
    private List<FieldDiff> parseDiff(String payload){return differences(FieldHistoryDetailsReader.read(null,payload));}
    private static List<FieldDiff> differences(FieldHistoryDetails snapshot){
        var result=new ArrayList<FieldDiff>();
        for(var f:snapshot.fields())result.add(new FieldDiff(f.path(),displayValue(f.before()),displayValue(f.after())));
        for(var section:snapshot.sections()){
            var c=section.rows();result.add(new FieldDiff(section.path(),"","добавлено: "+c.added()+", удалено: "+c.removed()+", изменено: "+c.changed()));
            for(var row:section.changes())for(var f:row.changes())result.add(new FieldDiff(section.path()+" #"+row.id()+" · "+f.path(),displayValue(f.before()),displayValue(f.after())));
        }
        return result;
    }
    private static String displayValue(FieldHistoryDetails.Value value){return switch(value.kind()){
        case ABSENT->"Не существовало";case NULL->"Не задано";case EMPTY->"Пустая строка";case MASKED->"Скрыто маской";
        case UNAVAILABLE->"Не записано";default->value.text()==null?value.reference()==null?"Не записано":String.valueOf(value.reference().id()):value.text();};}
    static String actionName(String action){return switch(action==null?"":action){case "INSERT"->"Создание";case "UPDATE"->"Изменение";case "DELETE"->"Удаление";default->action==null?"":action;};}
    private static void set(ComboBox<String> input,String value){if(value==null)input.clear();else input.setValue(value);}
}
