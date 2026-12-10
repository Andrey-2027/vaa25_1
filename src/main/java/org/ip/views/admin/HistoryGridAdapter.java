package org.ip.views.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.data.provider.AbstractBackEndDataProvider;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.QuerySortOrder;
import com.vaadin.flow.data.provider.SortDirection;
import com.vaadin.flow.function.ValueProvider;
import org.ipro.filtergrid.FieldFilter;
import org.ipro.filtergrid.FilterGrid;
import org.ipro.filtergrid.FilterSpecification;
import org.ipro.filtergrid.TextFilter;
import org.ipro.filtergrid.ActiveFilterChip;
import org.ipro.filtergrid.VisualFilterDialog;
import org.ipro.filtergrid.filter.FilterFieldResolver;
import org.ipro.filtergrid.filter.FilterNode;
import org.ipro.filtergrid.filter.FilterGroup;
import org.ipro.filtergrid.filter.FilterConditionNode;
import org.ipro.filtergrid.filter.FilterDataType;
import org.ipro.filtergrid.filter.FilterOperator;
import org.ipro.filtergrid.filter.FilterCondition;
import org.ipro.filtergrid.filter.LogicalOperator;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Action;
import org.ipro.telemetry.api.FieldHistory.Filter;
import org.ipro.telemetry.api.FieldHistory.Row;
import org.ipro.telemetry.api.FieldHistory.Summary;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

/** Server adapter for the history screen assembled in DG2-13. No SQL, JPA predicates or payload loading. */
final class HistoryGridAdapter extends FilterGrid<Row> {
    enum TextCriterion { ENTITY, ENTITY_ID, USER_ID, RECORD_CODE, RECORD_NAME, FIELD_PATH, VALUE_TEXT, TRACE_ID }
    private record Binding<T>(Supplier<T> read,Consumer<T> write) { }
    private static final Set<String> SORTS=Set.of("id","changedAt","changeType","entity","entityId","userId",
            "recordCode","recordName","fieldCount","traceId");
    private final FieldHistory history;
    private final Map<TextCriterion,Binding<String>> text=new EnumMap<>(TextCriterion.class);
    private final Map<String,String> sorts=new LinkedHashMap<>();
    private final Set<String> boundColumns=new HashSet<>();
    private final Map<String,FieldFilter<? super Row>> controls=new LinkedHashMap<>();
    private Binding<Set<Action>> actions;
    private Filter base=Filter.all();
    private DiagnosticsState.HistoryRecord recordScope;
    void scope(DiagnosticsState.HistoryRecord value){recordScope=value;resetRange();}
    private final Map<String,FieldHistory.MetadataField> metadataColumns=new LinkedHashMap<>();
    private com.vaadin.flow.component.textfield.TextField pendingField;
    private java.util.concurrent.atomic.AtomicReference<String> pendingPath;
    private com.vaadin.flow.component.textfield.TextField pendingValue;
    private VisualFilterDialog pendingDialog;
    private boolean ready,syncing,withSummaries,failureInRevision;
    enum LoadState { LOADING, READY, EMPTY, ERROR }
    private long revision;
    private Long knownCount;
    private Consumer<LoadState> loadListener=value->{};
    private Consumer<RuntimeException> failureListener;
    private final Map<Long,Summary> summaries=new LinkedHashMap<>(32,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long,Summary> entry){return size()>600;}
    };
    void withSummaries(){withSummaries=true;}
    Summary summary(long id){return summaries.get(id);}
    void onLoad(Consumer<LoadState> listener){loadListener=Objects.requireNonNull(listener);}
    void onFailure(Consumer<RuntimeException> listener){failureListener=Objects.requireNonNull(listener);}
    private void failed(RuntimeException failure,long capturedRevision){
        if(capturedRevision!=revision)return;
        summaries.clear();knownCount=null;
        if(failureListener==null)throw failure;
        failureInRevision=true;loadListener.accept(LoadState.ERROR);failureListener.accept(failure);
    }
    private LongConsumer countListener=count->{};

    HistoryGridAdapter(FieldHistory history) {
        super(Row.class);this.history=Objects.requireNonNull(history,"history");
        SORTS.forEach(key->sorts.put(key,key));
        setCompact(true);setVisualFilterButtonVisible(false);setConditionalFormatButtonVisible(false);
        enableQuickSearch();getQuickSearchField().setMaxLength(512);getGrid().setPageSize(50);
        setDataProvider(new Provider());
        getGrid().addSortListener(event->resetRange());
        ready=true;
    }

    /** A display-only column passes null as sortProperty; virtual keys never become backend fields. */
    Grid.Column<Row> addServerColumn(String key,String header,String sortProperty,ValueProvider<Row,?> value) {
        Objects.requireNonNull(key,"key");
        if(sortProperty!=null && !SORTS.contains(sortProperty))throw new IllegalArgumentException("Unsupported history sort: "+sortProperty);
        var column=addColumn(key,sortProperty==null?key:sortProperty,header,false,value);
        if(sortProperty==null){sorts.remove(key);column.setSortable(false);}
        else sorts.put(key,sortProperty);
        return column;
    }

    TextFilter<Row> standardText(String column,FieldHistory.MetadataField field){
        requireColumn(column);var filter=new TextFilter<Row>();filter.getTextField().setMaxLength(512);
        metadataColumns.put(column,field);boundColumns.add(column);addFilter(column,field.name(),filter);return filter;
    }

    void advanced(HistoryLabels labels){
        var resolver=metadataResolver();
        // A non-rendered column control puts the linked payload condition in the native footer.
        var marker=new com.vaadin.flow.component.html.Span();marker.setVisible(false);
        var linked=new FieldFilter<Row>(){
            public Component getComponent(){return marker;}
            public FilterSpecification<Row> createSpecification(String ignored){return null;}
            public boolean hasActiveValue(){return base.fieldPath()!=null||base.valueText()!=null;}
            public String getDisplayValue(){return (base.fieldPath()==null?"Любое поле":labels.field(selectedEntity(),base.fieldPath()))
                +(base.valueText()==null?"":" содержит «"+base.valueText()+"»");}
            public String getFilterTypeLabel(){return "";}
            public void clearValue(){setLinked(null,null);if(pendingDialog!=null&&pendingDialog.isOpened()){pendingPath.set(null);pendingField.clear();pendingValue.clear();}}
        };
        controls.put("summary",linked);boundColumns.add("summary");addFilter("summary","fieldValue",linked);
        enableVisualFilter(resolver);
        enableVisualFilter(()->{
            pendingField=new com.vaadin.flow.component.textfield.TextField("Изменённое поле");
            pendingField.setWidthFull();pendingField.setReadOnly(true);pendingField.setPlaceholder("Любое поле");
            pendingPath=new java.util.concurrent.atomic.AtomicReference<>(base.fieldPath());
            var display=pendingField;var path=pendingPath;
            if(path.get()!=null)display.setValue(labels.field(selectedEntity(),path.get()));
            var choose=new com.vaadin.flow.component.button.Button("…");choose.setAriaLabel("Выбрать изменённое поле");choose.setTooltipText("Выбрать изменённое поле");
            choose.addClickListener(e->chooseField(labels,display,path,choose));
            var clear=new com.vaadin.flow.component.button.Button("×",e->{path.set(null);display.clear();});
            clear.setAriaLabel("Очистить выбранное поле");clear.setTooltipText("Очистить выбранное поле");
            for(var button:List.of(choose,clear))button.addThemeVariants(com.vaadin.flow.component.button.ButtonVariant.LUMO_SMALL,com.vaadin.flow.component.button.ButtonVariant.LUMO_TERTIARY);
            var buttons=new com.vaadin.flow.component.orderedlayout.HorizontalLayout(choose,clear);buttons.setSpacing(false);display.setSuffixComponent(buttons);
            pendingValue=new com.vaadin.flow.component.textfield.TextField("Сохранённое значение содержит");pendingValue.setWidthFull();pendingValue.setMaxLength(512);
            pendingValue.setValue(base.valueText()==null?"":base.valueText());
            var dialog=new VisualFilterDialog(resolver,visualFilter(),()->{
                var chips=new ArrayList<ActiveFilterChip>();
                for(var entry:getFilterEntries())if(entry.filter.hasActiveValue())chips.add(new ActiveFilterChip(entry.columnKey,
                    getGrid().getColumnByKey(entry.columnKey)==null?entry.columnKey:switch(entry.columnKey){case "record"->"Запись";case "summary"->"Что изменено";case "who"->"Кто";case "entity"->"Объект";case "action"->"Действие";default->entry.columnKey;},entry.filter.getFilterTypeLabel(),entry.filter.getDisplayValue()));
                return chips;
            },column->{var f=getColumnFilter(column);if(f!=null)f.clearValue();updateFilterFooter();onFilterChanged();});
            var existing=dialog.getChildren().toList();dialog.removeAll();
            var linkedInputs=new com.vaadin.flow.component.orderedlayout.HorizontalLayout(pendingField,pendingValue);linkedInputs.setWidthFull();linkedInputs.setWrap(true);linkedInputs.setAlignItems(com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment.END);
            pendingField.getStyle().set("flex","1 1 260px");pendingValue.getStyle().set("flex","1 1 220px");
            dialog.add(linkedInputs);existing.forEach(dialog::add);pendingDialog=dialog;return dialog;
        });
        setVisualFilterButtonVisible(true);visualFilterButton().setText("Расширенный фильтр");
    }
    private String selectedEntity(){return recordScope!=null?recordScope.entity():text.containsKey(TextCriterion.ENTITY)?text.get(TextCriterion.ENTITY).read().get():base.entity();}
    private void chooseField(HistoryLabels labels,com.vaadin.flow.component.textfield.TextField display,
            java.util.concurrent.atomic.AtomicReference<String> path,com.vaadin.flow.component.button.Button opener){
        var available=labels.fields(selectedEntity());
        var choices=available.keySet().stream().sorted(java.util.Comparator.comparing(available::get)).toList();
        var dialog=new com.vaadin.flow.component.dialog.Dialog();dialog.setHeaderTitle("Выбор изменённого поля");
        dialog.setWidth("min(760px,94vw)");dialog.setHeight("min(560px,75vh)");dialog.setCloseOnOutsideClick(false);dialog.addClassName("tl-history-field-dialog");
        var search=new com.vaadin.flow.component.textfield.TextField();search.setAriaLabel("Поиск поля");search.setPlaceholder("Название или технический путь");search.setWidthFull();search.setClearButtonVisible(true);
        search.setValueChangeMode(com.vaadin.flow.data.value.ValueChangeMode.EAGER);
        var grid=new com.vaadin.flow.component.grid.Grid<String>();grid.setSizeFull();grid.addColumn(available::get).setHeader("Поле").setFlexGrow(2);
        grid.addColumn(value->value).setHeader("Технический путь").setFlexGrow(1);grid.setItems(choices);
        var select=new com.vaadin.flow.component.button.Button("Выбрать");select.setEnabled(false);
        Runnable accept=()->grid.asSingleSelect().getOptionalValue().ifPresent(value->{path.set(value);display.setValue(available.get(value));dialog.close();});
        select.addClickListener(e->accept.run());grid.addSelectionListener(e->select.setEnabled(!e.getAllSelectedItems().isEmpty()));
        grid.addItemDoubleClickListener(e->{grid.select(e.getItem());accept.run();});
        search.addValueChangeListener(e->{String term=e.getValue().strip().toLowerCase(java.util.Locale.ROOT);
            grid.deselectAll();grid.setItems(choices.stream().filter(value->value.toLowerCase(java.util.Locale.ROOT).contains(term)||available.get(value).toLowerCase(java.util.Locale.ROOT).contains(term)).toList());});
        if(path.get()!=null&&available.containsKey(path.get()))grid.select(path.get());
        var content=new com.vaadin.flow.component.orderedlayout.VerticalLayout(search,grid);content.setSizeFull();content.setPadding(false);content.setSpacing(false);content.setFlexGrow(1,grid);content.getStyle().set("min-height","0");
        dialog.add(content);dialog.getFooter().add(new com.vaadin.flow.component.button.Button("Отмена",e->dialog.close()),select);
        dialog.addOpenedChangeListener(e->{if(e.isOpened())search.focus();else opener.focus();});dialog.open();
    }
    private void setLinked(String field,String value){
        base=new Filter(base.from(),base.to(),base.entity(),base.entityId(),base.userId(),base.actions(),base.recordCode(),base.recordName(),field,value,base.quickText(),base.traceId(),base.expression());
    }
    private static FilterFieldResolver metadataResolver(){
        var fields=new ArrayList<FilterFieldResolver.ResolvedFilterField>();
        var titles=Map.ofEntries(Map.entry("RECORD","Запись: код или наименование"),Map.entry("RECORD_CODE","Код записи"),Map.entry("RECORD_NAME","Наименование записи"),
            Map.entry("ENTITY_ID","ID записи"),Map.entry("USER_ID","Пользователь"),Map.entry("ENTITY","Объект: техническое имя"),Map.entry("TRACE_ID","Trace ID"),Map.entry("ACTION","Действие"),Map.entry("CHANGED_AT","Дата изменения (МСК)"));
        for(var field:FieldHistory.MetadataField.values())fields.add(new FilterFieldResolver.ResolvedFilterField(field.name(),titles.get(field.name()),field==FieldHistory.MetadataField.CHANGED_AT?LocalDate.class:field==FieldHistory.MetadataField.ACTION?Action.class:String.class,
            field==FieldHistory.MetadataField.CHANGED_AT?FilterDataType.DATE:field==FieldHistory.MetadataField.ACTION?FilterDataType.ENUM:FilterDataType.TEXT,true));
        return new FilterFieldResolver(){
            public ResolvedFilterField resolve(String path){return fields.stream().filter(f->f.path().equals(path)).findFirst().orElseThrow(()->new IllegalArgumentException("Unknown history field: "+path));}
            public List<ResolvedFilterField> fields(){return List.copyOf(fields);}
            public List<?> valueOptions(ResolvedFilterField field){return field.path().equals("ACTION")?List.of(Action.values()):List.of();}
        };
    }
    private static FieldHistory.Expression compile(FilterNode node){
        return compile(node,0,new int[]{0});
    }
    private static FieldHistory.Expression compile(FilterNode node,int depth,int[] budget){
        if(node==null)return null;
        if(depth>6||++budget[0]>80)throw new IllegalArgumentException("Слишком сложный фильтр истории");
        if(node instanceof FilterGroup group){var children=group.children().stream().map(child->compile(child,depth+1,budget)).filter(Objects::nonNull).toList();return children.isEmpty()?null:new FieldHistory.Group(group.operator()==LogicalOperator.OR,children);}
        var c=((FilterConditionNode)node).condition();
        var field=FieldHistory.MetadataField.valueOf(c.path());
        var expected=metadataResolver().resolve(c.path()).dataType();if(c.dataType()!=expected)throw new IllegalArgumentException("Wrong history condition type");
        var op=FieldHistory.Comparison.valueOf(c.operator().name());
        var values=c.operator()==FilterOperator.IN?c.inValues().stream().map(Object::toString).toList():
            FilterCondition.requiresNoValue(c.operator())?List.<String>of():c.operator()==FilterOperator.BETWEEN?List.of(c.value(),c.valueTo()):List.of(c.value());
        if(values.stream().anyMatch(String::isBlank))throw new IllegalArgumentException("Укажите значение условия истории");
        if(field==FieldHistory.MetadataField.CHANGED_AT&&!values.isEmpty()){
            var dates=values.stream().map(LocalDate::parse).toList();
            java.util.function.Function<LocalDate,String> start=d->d.atStartOfDay(TelemetryUi.ZONE).toInstant().toString();
            if(op==FieldHistory.Comparison.EQ||op==FieldHistory.Comparison.NE||op==FieldHistory.Comparison.IN){
                boolean negative=op==FieldHistory.Comparison.NE;
                var ranges=dates.stream().map(d->(FieldHistory.Expression)new FieldHistory.Group(negative,List.of(
                    new FieldHistory.Condition(field,negative?FieldHistory.Comparison.LT:FieldHistory.Comparison.GE,List.of(start.apply(d))),
                    new FieldHistory.Condition(field,negative?FieldHistory.Comparison.GE:FieldHistory.Comparison.LT,List.of(start.apply(d.plusDays(1))))))).toList();
                return ranges.size()==1?ranges.getFirst():new FieldHistory.Group(true,ranges);
            }
            if(op==FieldHistory.Comparison.BETWEEN)return new FieldHistory.Group(false,List.of(
                new FieldHistory.Condition(field,FieldHistory.Comparison.GE,List.of(start.apply(dates.getFirst()))),new FieldHistory.Condition(field,FieldHistory.Comparison.LT,List.of(start.apply(dates.getLast().plusDays(1))))));
            if(op==FieldHistory.Comparison.GT||op==FieldHistory.Comparison.LE){values=List.of(start.apply(dates.getFirst().plusDays(1)));op=op==FieldHistory.Comparison.GT?FieldHistory.Comparison.GE:FieldHistory.Comparison.LT;}
            else values=dates.stream().map(start).toList();
        }
        return new FieldHistory.Condition(field,op,values);
    }
    @Override protected void validateVisualFilter(FilterNode filter){
        var expression=compile(filter);new Filter(null,null,null,null,null,Set.of(),null,null,null,null,null,null,expression);
    }
    @Override public boolean openVisualFilterDialog(){
        boolean opened=super.openVisualFilterDialog();
        if(opened){
            var field=pendingPath;var value=pendingValue;
            pendingDialog.addApplyListener(filter->{
                validateVisualFilter(filter);
                setLinked(field.get(),value.getValue());
                super.setVisualFilter(filter);
            });
        }
        return opened;
    }

    /** The screen supplies labels/metadata selectors. read returns a technical key; write accepts null to clear. */
    void bindTextFilter(String column,TextCriterion criterion,FieldFilter<Row> control,Supplier<String> read,Consumer<String> write) {
        requireColumn(column);Objects.requireNonNull(criterion,"criterion");Objects.requireNonNull(control,"control");
        if(text.containsKey(criterion))throw new IllegalArgumentException("History criterion already bound: "+criterion);
        var binding=new Binding<>(Objects.requireNonNull(read),Objects.requireNonNull(write));
        syncing=true;
        try {binding.write().accept(value(base,criterion));text.put(criterion,binding);}
        finally {syncing=false;}
        var server=serverControl(control,()->{
            String v=binding.read().get();return v!=null && !v.isBlank();
        });
        boundColumns.add(column);controls.put(column,server);addFilter(column,criterion.name(),server);
    }

    void bindActionFilter(String column,FieldFilter<Row> control,Supplier<Set<Action>> read,Consumer<Set<Action>> write) {
        requireColumn(column);Objects.requireNonNull(control,"control");
        if(actions!=null)throw new IllegalArgumentException("History actions already bound");
        var binding=new Binding<>(Objects.requireNonNull(read),Objects.requireNonNull(write));
        syncing=true;
        try {binding.write().accept(base.actions());actions=binding;}
        finally {syncing=false;}
        var server=serverControl(control,()->{
            var v=binding.read().get();return v!=null && !v.isEmpty();
        });
        boundColumns.add(column);controls.put(column,server);addFilter(column,"actions",server);
    }

    /** One header control can select both the changed field and its value. */
    void bindFieldValueFilter(String column,FieldFilter<Row> control,Supplier<String> fieldRead,Consumer<String> fieldWrite,
                             Supplier<String> valueRead,Consumer<String> valueWrite) {
        requireColumn(column);Objects.requireNonNull(control,"control");
        if(text.containsKey(TextCriterion.FIELD_PATH)||text.containsKey(TextCriterion.VALUE_TEXT))
            throw new IllegalArgumentException("History field/value criterion already bound");
        var field=new Binding<>(Objects.requireNonNull(fieldRead),Objects.requireNonNull(fieldWrite));
        var value=new Binding<>(Objects.requireNonNull(valueRead),Objects.requireNonNull(valueWrite));
        syncing=true;
        try {
            field.write().accept(base.fieldPath());value.write().accept(base.valueText());
            text.put(TextCriterion.FIELD_PATH,field);text.put(TextCriterion.VALUE_TEXT,value);
        } finally {syncing=false;}
        var server=serverControl(control,()->{
            String f=field.read().get(),v=value.read().get();return f!=null&&!f.isBlank() || v!=null&&!v.isBlank();
        });
        boundColumns.add(column);controls.put(column,server);addFilter(column,"fieldValue",server);
    }

    void bindRecordFilter(String column,FieldFilter<Row> control,
            Supplier<String> codeRead,Consumer<String> codeWrite,Supplier<String> nameRead,Consumer<String> nameWrite,
            Supplier<String> idRead,Consumer<String> idWrite) {
        requireColumn(column);Objects.requireNonNull(control);
        var bindings=Map.of(TextCriterion.RECORD_CODE,new Binding<>(codeRead,codeWrite),
            TextCriterion.RECORD_NAME,new Binding<>(nameRead,nameWrite),TextCriterion.ENTITY_ID,new Binding<>(idRead,idWrite));
        if(bindings.keySet().stream().anyMatch(text::containsKey))throw new IllegalArgumentException("History record criterion already bound");
        syncing=true;
        try{bindings.forEach((key,binding)->{binding.write().accept(value(base,key));text.put(key,binding);});}
        finally{syncing=false;}
        var server=serverControl(control,()->bindings.values().stream().anyMatch(b->b.read().get()!=null&&!b.read().get().isBlank()));
        boundColumns.add(column);controls.put(column,server);addFilter(column,"record",server);
    }

    private FieldFilter<Row> serverControl(FieldFilter<Row> control,Supplier<Boolean> active) {
        return new FieldFilter<>() {
            public Component getComponent(){return control.getComponent();}
            public FilterSpecification<Row> createSpecification(String ignored){return null;}
            public boolean hasActiveValue(){return active.get();}
            public String getDisplayValue(){return control.getDisplayValue();}
            public String getFilterTypeLabel(){return control.getFilterTypeLabel();}
            public void clearValue(){control.clearValue();}
        };
    }

    private void requireColumn(String key) {
        if(getGrid().getColumnByKey(key)==null)throw new IllegalArgumentException("Unknown history column: "+key);
        if(boundColumns.contains(key))throw new IllegalArgumentException("History column already has a filter: "+key);
    }

    /** One immutable capture for an entire client range, including all of its bounded server pages. */
    Filter filter() {
        var expressions=new ArrayList<FieldHistory.Expression>();if(base.expression()!=null)expressions.add(base.expression());
        var visual=compile(visualFilter());if(visual!=null)expressions.add(visual);
        for(var entry:getFilterEntries())if(metadataColumns.containsKey(entry.columnKey)&&entry.filter instanceof TextFilter<?> standard){
            if(standard.hasActiveValue())expressions.add(new FieldHistory.Condition(metadataColumns.get(entry.columnKey),switch(java.util.Optional.ofNullable(standard.getModeSelect().getValue()).orElse(TextFilter.FilterMode.CONTAINS)){
                case CONTAINS->FieldHistory.Comparison.CONTAINS;case NOT_CONTAINS->FieldHistory.Comparison.NOT_CONTAINS;case EQUALS->FieldHistory.Comparison.EQ;case NOT_EQUALS->FieldHistory.Comparison.NE;
                case STARTS_WITH->FieldHistory.Comparison.STARTS_WITH;case ENDS_WITH->FieldHistory.Comparison.ENDS_WITH;},List.of(standard.getTextField().getValue())));
        }else if(controls.get(entry.columnKey)!=entry.filter)
            throw new IllegalArgumentException("History column filter has no server mapping: "+entry.columnKey);
        var values=new EnumMap<TextCriterion,String>(TextCriterion.class);
        text.forEach((key,binding)->values.put(key,binding.read().get()));
        return new Filter(base.from(),base.to(),recordScope==null?bound(values,TextCriterion.ENTITY):recordScope.entity(),recordScope==null?bound(values,TextCriterion.ENTITY_ID):recordScope.id(),
                bound(values,TextCriterion.USER_ID),actions==null?base.actions():actions.read().get(),
                bound(values,TextCriterion.RECORD_CODE),bound(values,TextCriterion.RECORD_NAME),bound(values,TextCriterion.FIELD_PATH),
                bound(values,TextCriterion.VALUE_TEXT),isQuickSearchEnabled()?getQuickSearchTerm():null,bound(values,TextCriterion.TRACE_ID),
                expressions.isEmpty()?null:expressions.size()==1?expressions.getFirst():new FieldHistory.Group(false,expressions));
    }

    void setFilter(Filter filter) {
        Objects.requireNonNull(filter,"filter");syncing=true;
        try {
            base=filter;text.forEach((key,binding)->binding.write().accept(value(filter,key)));
            if(actions!=null)actions.write().accept(filter.actions());
            setQuickSearchTerm(filter.quickText());
        } finally {syncing=false;}
        updateFilterFooter();
        resetRange();
    }

    void setPeriod(Instant from,Instant to) {
        var f=filter();setFilter(new Filter(from,to,unscoped(TextCriterion.ENTITY,f.entity()),unscoped(TextCriterion.ENTITY_ID,f.entityId()),f.userId(),f.actions(),f.recordCode(),f.recordName(),
                f.fieldPath(),f.valueText(),f.quickText(),f.traceId(),base.expression()));
    }
    private String unscoped(TextCriterion criterion,String effective){
        if(recordScope==null)return effective;
        return text.containsKey(criterion)?text.get(criterion).read().get():value(base,criterion);
    }

    void setCalendarPeriod(LocalDate from,LocalDate to) {
        setPeriod(from==null?null:from.atStartOfDay(TelemetryUi.ZONE).toInstant(),
                to==null?null:to.plusDays(1).atStartOfDay(TelemetryUi.ZONE).toInstant());
    }

    /** Clear conditions while retaining the explicitly selected period. */
    void resetFilters(){syncing=true;try{clearVisualFilter();for(String key:metadataColumns.keySet())getColumnFilter(key).clearValue();
        setFilter(new Filter(base.from(),base.to(),null,null,null,Set.of(),null,null,null,null,null,null));}finally{syncing=false;}updateFilterFooter();resetRange();}
    void onCount(LongConsumer listener){countListener=Objects.requireNonNull(listener);}

    record TextState(TextFilter.FilterMode mode,String value) { }
    record ColumnOrder(String key,SortDirection direction) { }
    record Controls(Filter base,FilterNode visual,Map<String,TextState> text,List<ColumnOrder> order) {
        Controls {text=Map.copyOf(text);order=List.copyOf(order);}
    }
    Controls captureControls(){
        var current=filter();var captured=new Filter(current.from(),current.to(),unscoped(TextCriterion.ENTITY,current.entity()),unscoped(TextCriterion.ENTITY_ID,current.entityId()),current.userId(),current.actions(),
            current.recordCode(),current.recordName(),current.fieldPath(),current.valueText(),current.quickText(),current.traceId(),base.expression());
        var fields=new LinkedHashMap<String,TextState>();
        for(var entry:getFilterEntries())if(entry.filter instanceof TextFilter<?> standard)fields.put(entry.columnKey,new TextState(standard.getModeSelect().getValue(),standard.getTextField().getValue()));
        return new Controls(captured,visualFilter(),fields,getGrid().getSortOrder().stream().map(s->new ColumnOrder(s.getSorted().getKey(),s.getDirection())).toList());
    }
    boolean restoreControls(Controls saved){
        if(captureControls().equals(saved))return false;
        syncing=true;
        try{
            base=saved.base();text.forEach((key,binding)->binding.write().accept(value(base,key)));if(actions!=null)actions.write().accept(base.actions());
            saved.text().forEach((key,value)->{TextFilter<Row> standard=getColumnFilter(key);standard.getModeSelect().setValue(value.mode());standard.getTextField().setValue(value.value());});
            super.setVisualFilter(saved.visual());setQuickSearchTerm(base.quickText());
            getGrid().sort(saved.order().stream().map(s->new com.vaadin.flow.component.grid.GridSortOrder<>(getGrid().getColumnByKey(s.key()),s.direction())).toList());
        }finally{syncing=false;}
        updateFilterFooter();resetRange();return true;
    }

    @Override public HistoryGridAdapter setQuickSearchEnabled(boolean enabled) {
        boolean changed=isQuickSearchEnabled()!=enabled;super.setQuickSearchEnabled(enabled);
        if(changed)resetRange();return this;
    }
    @Override protected void onFilterChanged(){resetRange();}
    private void resetRange() {
        if(!ready || syncing)return;
        revision++;failureInRevision=false;knownCount=null;summaries.clear();
        getGrid().deselectAll();getGrid().scrollToStart();super.refreshAll();
    }

    @Override public void refreshAll(){resetRange();}

    private String bound(Map<TextCriterion,String> values,TextCriterion key){return values.containsKey(key)?values.get(key):value(base,key);}
    private static String value(Filter f,TextCriterion key) {
        return switch(key) {
            case ENTITY->f.entity();case ENTITY_ID->f.entityId();case USER_ID->f.userId();case RECORD_CODE->f.recordCode();
            case RECORD_NAME->f.recordName();case FIELD_PATH->f.fieldPath();case VALUE_TEXT->f.valueText();case TRACE_ID->f.traceId();
        };
    }

    private Sort sorting(List<QuerySortOrder> requested) {
        var result=new ArrayList<Sort.Order>();var used=new HashSet<String>();
        for(var item:requested) {
            String property=sorts.get(item.getSorted());
            if(property==null || !used.add(property))throw new IllegalArgumentException("Unsupported history sort: "+item.getSorted());
            result.add(new Sort.Order(item.getDirection()==SortDirection.ASCENDING?Sort.Direction.ASC:Sort.Direction.DESC,property));
        }
        return Sort.by(result);
    }
    Sort sorting(){return sorting(getGrid().getSortOrder().stream().map(s->new QuerySortOrder(s.getSorted().getKey(),s.getDirection())).toList());}

    private final class Provider extends AbstractBackEndDataProvider<Row,Void> {
        @Override public Object getId(Row row){return row.id();}
        @Override protected int sizeInBackEnd(Query<Row,Void> query) {
            sorting(query.getSortOrders());
            long capturedRevision=revision;
            if(failureInRevision)return 0;
            try {
                loadListener.accept(LoadState.LOADING);long total=history.count(filter());
                if(capturedRevision!=revision)return 0;
                if(total<0 || total>Integer.MAX_VALUE)throw new IllegalStateException("Выборка истории слишком велика для таблицы. Сузьте период.");
                knownCount=total;countListener.accept(total);loadListener.accept(total==0?LoadState.EMPTY:LoadState.READY);return (int)total;
            }catch(RuntimeException failure){failed(failure,capturedRevision);return 0;}
        }
        @Override protected Stream<Row> fetchFromBackEnd(Query<Row,Void> query) {
            if(query.getOffset()<0 || query.getLimit()<0 || query.getLimit()==Integer.MAX_VALUE)
                throw new IllegalArgumentException("Для истории требуется ограниченный диапазон строк");
            // Grid supplies a comparator alongside backend sort orders even for lazy providers.
            // Use the orders only; a comparator without a backend equivalent cannot sort the full history.
            if(query.getInMemorySorting()!=null && query.getSortOrders().isEmpty())
                throw new IllegalArgumentException("History sorting must run on the server");
            var captured=filter();var sort=sorting(query.getSortOrders());long capturedRevision=revision;
            Iterator<Row> rows=new Iterator<>() {
                long offset=query.getOffset();int remaining=query.getLimit(),index;List<Row> page=List.of();boolean done;
                public boolean hasNext() {
                    if(capturedRevision!=revision||failureInRevision){done=true;page=List.of();return false;}
                    if(index<page.size())return true;
                    if(done || remaining==0)return false;
                    int size=Math.min(remaining,200);
                    if(capturedRevision!=revision){done=true;return false;}
                    try {
                        loadListener.accept(LoadState.LOADING);
                        page=List.copyOf(Objects.requireNonNull(history.fetch(captured,new OffsetPage(offset,size,sort)),"history range"));index=0;
                        if(page.size()>size)throw new IllegalStateException("History server returned an oversized page");
                        if(capturedRevision!=revision||failureInRevision){done=true;page=List.of();return false;}
                        if(withSummaries&&!page.isEmpty()){
                            var batch=history.summaries(page.stream().map(Row::id).toList());
                            if(capturedRevision!=revision||failureInRevision){done=true;page=List.of();return false;}
                            for(var row:page){var summary=batch.get(row.id());if(summary!=null)summaries.put(row.id(),summary);}
                        }
                        offset=Math.addExact(offset,page.size());remaining-=page.size();done=page.size()<size;
                        loadListener.accept(page.isEmpty()&&Long.valueOf(0).equals(knownCount)?LoadState.EMPTY:LoadState.READY);
                        return !page.isEmpty();
                    }catch(RuntimeException failure){done=true;page=List.of();failed(failure,capturedRevision);return false;}
                }
                public Row next(){if(!hasNext())throw new NoSuchElementException();return page.get(index++);}
            };
            return StreamSupport.stream(Spliterators.spliteratorUnknownSize(rows,Spliterator.ORDERED|Spliterator.NONNULL),false);
        }
    }

    private record OffsetPage(long offset,int size,Sort sort) implements Pageable {
        public int getPageNumber(){return Math.toIntExact(offset/size);}public int getPageSize(){return size;}public long getOffset(){return offset;}
        public Sort getSort(){return sort;}public Pageable next(){return new OffsetPage(Math.addExact(offset,size),size,sort);}
        public Pageable previousOrFirst(){return new OffsetPage(Math.max(0,offset-size),size,sort);}public Pageable first(){return new OffsetPage(0,size,sort);}
        public Pageable withPage(int page){if(page<0)throw new IllegalArgumentException("Negative history page");return new OffsetPage(Math.multiplyExact((long)page,size),size,sort);}
        public boolean hasPrevious(){return offset>0;}
    }
}
