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
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Action;
import org.ipro.telemetry.api.FieldHistory.Filter;
import org.ipro.telemetry.api.FieldHistory.Row;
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
    private boolean ready,syncing;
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
        if(visualFilter()!=null)throw new IllegalArgumentException("Visual history filters require an explicit server mapping");
        for(var entry:getFilterEntries())if(controls.get(entry.columnKey)!=entry.filter)
            throw new IllegalArgumentException("History column filter has no server mapping: "+entry.columnKey);
        var values=new EnumMap<TextCriterion,String>(TextCriterion.class);
        text.forEach((key,binding)->values.put(key,binding.read().get()));
        return new Filter(base.from(),base.to(),bound(values,TextCriterion.ENTITY),bound(values,TextCriterion.ENTITY_ID),
                bound(values,TextCriterion.USER_ID),actions==null?base.actions():actions.read().get(),
                bound(values,TextCriterion.RECORD_CODE),bound(values,TextCriterion.RECORD_NAME),bound(values,TextCriterion.FIELD_PATH),
                bound(values,TextCriterion.VALUE_TEXT),isQuickSearchEnabled()?getQuickSearchTerm():null,bound(values,TextCriterion.TRACE_ID));
    }

    void setFilter(Filter filter) {
        Objects.requireNonNull(filter,"filter");syncing=true;
        try {
            base=filter;text.forEach((key,binding)->binding.write().accept(value(filter,key)));
            if(actions!=null)actions.write().accept(filter.actions());
            setQuickSearchTerm(filter.quickText());
        } finally {syncing=false;}
        resetRange();
    }

    void setPeriod(Instant from,Instant to) {
        var f=filter();setFilter(new Filter(from,to,f.entity(),f.entityId(),f.userId(),f.actions(),f.recordCode(),f.recordName(),
                f.fieldPath(),f.valueText(),f.quickText(),f.traceId()));
    }

    void setCalendarPeriod(LocalDate from,LocalDate to) {
        setPeriod(from==null?null:from.atStartOfDay(TelemetryUi.ZONE).toInstant(),
                to==null?null:to.plusDays(1).atStartOfDay(TelemetryUi.ZONE).toInstant());
    }

    /** Clear conditions while retaining the explicitly selected period. */
    void resetFilters(){setFilter(new Filter(base.from(),base.to(),null,null,null,Set.of(),null,null,null,null,null,null));}
    void onCount(LongConsumer listener){countListener=Objects.requireNonNull(listener);}

    @Override public HistoryGridAdapter setQuickSearchEnabled(boolean enabled) {
        boolean changed=isQuickSearchEnabled()!=enabled;super.setQuickSearchEnabled(enabled);
        if(changed)resetRange();return this;
    }
    @Override protected void onFilterChanged(){resetRange();}
    private void resetRange() {
        if(!ready || syncing)return;
        getGrid().deselectAll();getGrid().scrollToStart();super.refreshAll();
    }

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

    private final class Provider extends AbstractBackEndDataProvider<Row,Void> {
        @Override public Object getId(Row row){return row.id();}
        @Override protected int sizeInBackEnd(Query<Row,Void> query) {
            sorting(query.getSortOrders());
            long total=history.count(filter());
            if(total<0 || total>Integer.MAX_VALUE)throw new IllegalStateException("Выборка истории слишком велика для таблицы. Сузьте период.");
            countListener.accept(total);return (int)total;
        }
        @Override protected Stream<Row> fetchFromBackEnd(Query<Row,Void> query) {
            if(query.getOffset()<0 || query.getLimit()<0 || query.getLimit()==Integer.MAX_VALUE)
                throw new IllegalArgumentException("Для истории требуется ограниченный диапазон строк");
            // Grid supplies a comparator alongside backend sort orders even for lazy providers.
            // Use the orders only; a comparator without a backend equivalent cannot sort the full history.
            if(query.getInMemorySorting()!=null && query.getSortOrders().isEmpty())
                throw new IllegalArgumentException("History sorting must run on the server");
            var captured=filter();var sort=sorting(query.getSortOrders());
            Iterator<Row> rows=new Iterator<>() {
                long offset=query.getOffset();int remaining=query.getLimit(),index;List<Row> page=List.of();boolean done;
                public boolean hasNext() {
                    if(index<page.size())return true;
                    if(done || remaining==0)return false;
                    int size=Math.min(remaining,200);
                    var response=Objects.requireNonNull(history.search(captured,new OffsetPage(offset,size,sort)),"history page");
                    page=List.copyOf(response.getContent());index=0;
                    if(page.size()>size)throw new IllegalStateException("History server returned an oversized page");
                    offset=Math.addExact(offset,page.size());remaining-=page.size();
                    done=page.size()<size || offset>=response.getTotalElements();
                    return !page.isEmpty();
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
