package org.ip.views.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.stream.Stream;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.AbstractBackEndDataProvider;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.SortDirection;
import com.vaadin.flow.data.value.ValueChangeMode;
import org.ipro.filtergrid.FieldFilter;
import org.ipro.filtergrid.FilterGrid;
import org.ipro.filtergrid.FilterSpecification;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.OperationJournal.Filter;
import org.ipro.telemetry.api.OperationJournal.Mode;
import org.ipro.telemetry.api.OperationJournal.Outcome;
import org.ipro.telemetry.api.OperationJournal.Row;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Pageable;

/** Server-paged operation groups; payloads are loaded only by explicit selection. */
final class JournalPanel extends VerticalLayout {
    private final OperationJournal operations;
    private final DiagnosticsState state;
    private final OperationJournal.Scope scope;
    private final JournalGrid grid=new JournalGrid();
    private final ComboBox<Mode> mode=new ComboBox<>("Показывать");
    private final ComboBox<Outcome> outcome=new ComboBox<>("Исход");
    private final ComboBox<String> category=new ComboBox<>("Категория");
    private final IntegerField minDuration=new IntegerField("Мин. длительность, мс");
    private final Checkbox n1Only=new Checkbox("Только N+1");
    private final Span info=new Span();
    private final Span total=new Span();
    private final Button detailsButton=new Button("Подробности");
    private final Button copyTraceButton=new Button("Копировать Trace ID");
    private String traceId;
    private int n1Threshold;
    void setN1Threshold(int threshold) { n1Threshold = threshold; }
    private TraceActions.Context traceActions;
    void setTraceActions(TraceActions.Context context) { traceActions=context; }

    JournalPanel(OperationJournal operations){this(operations,new DiagnosticsState());}
    JournalPanel(OperationJournal operations,DiagnosticsState state){
        this(operations,state,null);
    }
    JournalPanel(OperationJournal operations,DiagnosticsState state,OperationJournal.Scope scope){
        this.operations=operations;this.state=state;this.scope=scope;setSizeFull();setPadding(false);setSpacing(false);addClassName("tl-journal");
        mode.setItems(Mode.values());mode.setItemLabelGenerator(m->m==Mode.ALL?"Всё":"Действия и проблемы");mode.setValue(Mode.ACTIONS_AND_PROBLEMS);
        // Historical WARN does not prove slowness: it also covers N+1 and incomplete measurement.
        outcome.setItems(Outcome.OK,Outcome.WARNING,Outcome.ERROR,Outcome.DENIED);
        outcome.setItemLabelGenerator(JournalPanel::outcomeName);outcome.setClearButtonVisible(true);
        category.setItems("ACTION","PERF_METHOD","PERF_SQL","ERROR","SECURITY","TRACE","APP");
        category.setItemLabelGenerator(DiagnosticsNames::category);category.setClearButtonVisible(true);
        mode.addValueChangeListener(e->refresh());n1Only.addValueChangeListener(e->refresh());
        minDuration.setMin(0);minDuration.setPlaceholder("≥ мс");
        grid.setCompact(true);grid.setVisualFilterButtonVisible(false);grid.setConditionalFormatButtonVisible(false);grid.enableQuickSearch();
        grid.addColumn("startedAt","Время (МСК)",r->TelemetryUi.formatTime(r.startedAt())).setWidth("205px").setFlexGrow(0);
        grid.addColumn("category","Категория",r->DiagnosticsNames.category(r.category()));
        grid.addColumn("user","Пользователь",Row::user);grid.textColumn("user");
        grid.addColumn("operation","Действие",r->DiagnosticsNames.operation(r.operation()));grid.textColumn("operation");
        grid.addColumn("entity","Объект / запись",r->DiagnosticsNames.entity(r.entity())+(r.entityId()==null?"":" #"+r.entityId()));grid.textColumn("entity");
        grid.addColumn("durationMs","Длит., мс",r->r.durationMs()==null?"":Math.round(r.durationMs()));
        grid.addColumn("outcome","Исход",r->outcomeName(r.outcome()));
        grid.controlColumn("category",category,"Категория");grid.controlColumn("outcome",outcome,"Исход");
        grid.controlColumn("durationMs",minDuration,"Минимальная длительность, мс");
        grid.addColumn("sqlCount","SQL, число",Row::sqlCount).setVisible(false);grid.addColumn("sqlTotalMs","SQL, мс",Row::sqlTotalMs).setVisible(false);
        grid.addComponentColumn("traceId","Trace ID",r->{var link=new Span(TelemetryUi.shortTrace(r.traceId()));
            link.setTitle(TelemetryUi.fullTrace(r.traceId()));link.getElement().addEventListener("click",e->showTrace(r.traceId()));return link;}).setSortable(false).setVisible(false);
        grid.addColumn("id","ID события",Row::primaryEventId).setVisible(false);
        Map.of("startedAt",175,"category",115,"user",105,"operation",220,"entity",175,"durationMs",95,"outcome",150)
                .forEach((key,width)->grid.getGrid().getColumnByKey(key).setAutoWidth(false).setWidth(width+"px").setResizable(true));
        grid.build();grid.getGrid().setPageSize(50);
        DiagnosticsViewport.track(grid.getGrid(),v->{state.viewport(DiagnosticsState.ListId.JOURNAL,v);remember(grid.getGrid().asSingleSelect().getValue());});
        grid.getGrid().sort(List.of(new GridSortOrder<>(grid.getGrid().getColumnByKey("startedAt"),SortDirection.DESCENDING)));
        grid.installProvider();
        grid.getGrid().asSingleSelect().addValueChangeListener(e->{
            var row=e.getValue();detailsButton.setEnabled(row!=null);copyTraceButton.setEnabled(row!=null&&row.traceId()!=null);
            if(row!=null){info.setText("Событий: "+row.eventCount());info.setTitle("Основное: №"+row.primaryEventId()+" · Совпадение фильтров: №"+row.matchedEventId());}
            else info.setText("");
            remember(row);
        });
        grid.getGrid().addSortListener(e->remember(grid.getGrid().asSingleSelect().getValue()));
        grid.getGrid().setPartNameGenerator(r->r.outcome()==Outcome.ERROR?"tl-row-error":r.outcome()!=Outcome.OK?"tl-row-warn":null);
        detailsButton.setEnabled(false);copyTraceButton.setEnabled(false);
        detailsButton.addClickListener(e->grid.getGrid().asSingleSelect().getOptionalValue().ifPresent(this::open));
        copyTraceButton.addClickListener(e->grid.getGrid().asSingleSelect().getOptionalValue().ifPresent(r->TelemetryUi.copyText(r.traceId())));
        grid.getGrid().addItemDoubleClickListener(e->{grid.getGrid().select(e.getItem());open(e.getItem());});
        var resetTrace=new Button("Сбросить Trace ID",e->showTrace(null));
        resetTrace.setVisible(false);
        mode.setLabel(null);mode.setAriaLabel("Состав журнала");mode.setWidth("190px");
        grid.getQuickSearchField().setWidth("180px");grid.getQuickSearchField().setAriaLabel("Поиск в журнале");
        var controls=new HorizontalLayout(grid.getQuickSearchField(),mode,n1Only,resetTrace,detailsButton,copyTraceButton,total,info);
        controls.addClassName("tl-journal-toolbar");controls.setWidthFull();
        controls.setWrap(true);controls.setAlignItems(Alignment.CENTER);add(controls,grid);setFlexGrow(1,grid);
        traceReset=resetTrace;
    }
    private void open(Row row){
        Runnable back=returnPoint();var opened=OperationDetailsView.openOperation(operations, row, n1Threshold, traceActions);
        if(opened.isPresent())opened.get().addOpenedChangeListener(e->{if(!e.isOpened())back.run();});else back.run();
    }
    Runnable returnPoint(){
        var selected=grid.getGrid().asSingleSelect().getValue();var key=selected==null?null:selected.key();
        var viewport=state.viewport(DiagnosticsState.ListId.JOURNAL);var captured=filter();var sorting=sort();
        return ()->{
            if(key==null){DiagnosticsViewport.restore(grid.getGrid(),viewport);return;}
            try {
                var found=operations.locate(captured,sorting,key);
                if(found.isPresent()){
                    var row=found.get().row();grid.getGrid().deselectAll();grid.getGrid().getDataProvider().refreshItem(row);grid.getGrid().select(row);
                    DiagnosticsViewport.restore(grid.getGrid(),viewport);
                }else{
                    boolean deleted=operations.details(key,PageRequest.of(0,1)).isEmpty();
                    grid.getGrid().deselectAll();grid.refreshAll();
                    info.setText(deleted?"Выбранная операция удалена из журнала. Выбор снят.":"Выбранная операция больше не входит в текущую выборку. Выбор снят.");
                    DiagnosticsViewport.restore(grid.getGrid(),viewport);
                }
            }catch(UnsupportedOperationException unsupported){DiagnosticsViewport.restore(grid.getGrid(),viewport);}
            catch(RuntimeException failure){info.setText("Не удалось проверить выбранную операцию. Обновите журнал.");}
        };
    }
    Filter filter(){var p=state.period();return new Filter(p.from(),p.to(),mode.getValue(),grid.getQuickSearchTerm(),category.getValue(),
            grid.value("user"),grid.value("operation"),grid.value("entity"),outcome.getValue(),
            minDuration.getValue()==null?null:minDuration.getValue().longValue(),n1Only.getValue(),state.exactId(),traceId,scope);}
    private Button traceReset;
    void showTrace(String id){traceId=id==null||id.isBlank()?null:id;if(traceReset!=null)traceReset.setVisible(traceId!=null);refresh();}
    void refresh(){grid.refreshAll();remember(grid.getGrid().asSingleSelect().getValue());}
    Grid<Row> grid(){return grid.getGrid();}
    private Sort sort(){var orders=grid.getGrid().getSortOrder().stream().map(o->new Sort.Order(o.getDirection()==SortDirection.ASCENDING?Sort.Direction.ASC:Sort.Direction.DESC,o.getSorted().getKey())).toList();return Sort.by(orders);}
    private void remember(Row row){var previous=state.journal();state.journal(new DiagnosticsState.JournalPosition(filter(),sort(),row==null?null:row.key(),
            state.viewport(DiagnosticsState.ListId.JOURNAL).firstVisibleItem(),previous==null?null:previous.splitterPosition()));}
    static String outcomeName(Outcome o){return o==null?"":switch(o){case OK->"OK";case SLOW->"Медленно";case WARNING->"Предупреждение";case ERROR->"Ошибка";case DENIED->"Отказ";};}

    private final class JournalGrid extends FilterGrid<Row>{
        private final Map<String,TextField> text=new LinkedHashMap<>();
        JournalGrid(){super(Row.class);}
        void controlColumn(String key,Component control,String label){
            if(control instanceof ComboBox<?> combo){combo.setLabel(null);combo.setAriaLabel(label);combo.setPlaceholder("Все");combo.setWidthFull();}
            if(control instanceof IntegerField number){number.setLabel(null);number.setAriaLabel(label);number.setWidthFull();number.setClearButtonVisible(true);}
            addFilter(key,key,new FieldFilter<Row>(){
                public Component getComponent(){return control;}
                public FilterSpecification<Row> createSpecification(String path){return null;}
            });
        }
        void textColumn(String field){
            TextField input=new TextField();input.setWidthFull();input.setClearButtonVisible(true);input.setValueChangeMode(ValueChangeMode.LAZY);
            input.setPlaceholder("Содержит…");text.put(field,input);
            addFilter(field,field,new FieldFilter<Row>(){
                public Component getComponent(){return input;}
                public FilterSpecification<Row> createSpecification(String path){return null;}
            });
        }
        String value(String key){return text.get(key).getValue();}
        @Override protected void onFilterChanged(){
            super.onFilterChanged();
            if(state!=null && text.containsKey("entity")) remember(getGrid().asSingleSelect().getValue());
        }
        void installProvider(){setDataProvider(new AbstractBackEndDataProvider<Row,Void>(){
            @Override public Object getId(Row row){return row.key();}
            protected Stream<Row> fetchFromBackEnd(Query<Row,Void> q){
                var capturedFilter=filter();var capturedSort=sort();
                var rows=new ArrayList<Row>();int offset=q.getOffset(),remaining=q.getLimit();
                while(remaining>0){
                    int size=Math.min(remaining,200);
                    var page=operations.search(capturedFilter,new OffsetPage(offset,size,capturedSort));
                    rows.addAll(page.getContent());
                    if(page.getNumberOfElements()<size || (long)offset+size>=page.getTotalElements())break;
                    offset=Math.addExact(offset,size);remaining-=size;
                }
                return rows.stream();
            }
            protected int sizeInBackEnd(Query<Row,Void> q){
                long count=operations.search(filter(),PageRequest.of(0,1)).getTotalElements();
                total.setText("Операций: "+count);return Math.toIntExact(count);
            }
        });}
    }
    private record OffsetPage(int offset,int size,Sort sort) implements Pageable {
        public int getPageNumber(){return offset/size;}
        public int getPageSize(){return size;}
        public long getOffset(){return offset;}
        public Sort getSort(){return sort;}
        public Pageable next(){return new OffsetPage(Math.addExact(offset,size),size,sort);}
        public Pageable previousOrFirst(){return new OffsetPage(Math.max(0,offset-size),size,sort);}
        public Pageable first(){return new OffsetPage(0,size,sort);}
        public Pageable withPage(int page){return new OffsetPage(Math.multiplyExact(page,size),size,sort);}
        public boolean hasPrevious(){return offset>0;}
    }
}
