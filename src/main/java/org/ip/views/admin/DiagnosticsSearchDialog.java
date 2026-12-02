package org.ip.views.admin;

import java.util.List;
import java.util.Optional;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.data.provider.SortDirection;
import org.ipro.form.DialogForm;
import org.ipro.telemetry.api.OperationJournal;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

/** Independent server-paged search. The source panel and its period/filters remain untouched. */
final class DiagnosticsSearchDialog extends DialogForm<Void> {
    private final OperationJournal operations;
    private final DiagnosticsState state;
    private final DiagnosticsState.Period period;
    private final String exactId;
    private final TraceActions.Context traceContext;
    private final int n1Threshold;
    private final String retentionHint;
    private final Grid<OperationJournal.Row> grid=new Grid<>();
    private final Span status=new Span(),scope=new Span();
    private final Button previous=new Button("Назад"),next=new Button("Далее"),open=new Button("Открыть операцию"),event=new Button("Открыть совпавшее событие");
    private final Button allTime=new Button("Искать за весь доступный срок");
    private boolean entirePeriod,loading;
    private int page;
    private OperationJournal.Key selected;
    private List<OperationJournal.Row> rows=List.of();

    DiagnosticsSearchDialog(OperationJournal operations,DiagnosticsState state,String term,int n1Threshold,TraceActions.Context traceContext,String retentionHint) {
        super("Поиск операции");this.operations=operations;this.state=state;this.period=state.period();this.exactId=DiagnosticsState.normalizeId(term);
        this.n1Threshold=n1Threshold;this.traceContext=traceContext;this.retentionHint=retentionHint==null?"":retentionHint;
        withoutOk();setEnterIsOk(false);setWidth("1200px");setHeight("min(720px, calc(100dvh - 24px))");
        setMaxWidth("calc(100vw - 24px)");setMaxHeight("calc(100dvh - 24px)");
        addClassName("tl-diagnostics-search");getBody().setSizeFull();getBody().getStyle().set("min-height","0").set("overflow","hidden");
        scope.getStyle().set("flex-shrink","0");status.getElement().setAttribute("role","status");status.getStyle().set("flex-shrink","0");
        grid.addColumn(r->TelemetryUi.formatTime(r.startedAt())).setKey("startedAt").setHeader("Время (МСК)").setSortable(true).setWidth("200px");
        grid.addColumn(r->DiagnosticsNames.operation(r.operation())).setKey("operation").setHeader("Действие").setSortable(true);
        grid.addColumn(OperationJournal.Row::user).setHeader("Пользователь");
        grid.addColumn(r->JournalPanel.outcomeName(r.outcome())).setHeader("Исход");
        grid.addColumn(r->r.key().operationId()==null?"Событие №"+r.key().eventId():r.key().operationId()).setHeader("operationId / событие");
        grid.addColumn(OperationJournal.Row::traceId).setHeader("Trace ID");
        grid.addColumn(r->(r.key().instanceId()==null?"Не сохранён":r.key().instanceId())+" / "+(r.key().runId()==null?"Не сохранён":r.key().runId())).setHeader("Экземпляр / запуск");
        grid.addThemeVariants(GridVariant.LUMO_COMPACT);grid.setSizeFull();grid.setPageSize(50);
        grid.setDataProvider(new com.vaadin.flow.data.provider.AbstractBackEndDataProvider<OperationJournal.Row,Void>(){
            @Override public Object getId(OperationJournal.Row row){return row.key();}
            @Override protected java.util.stream.Stream<OperationJournal.Row> fetchFromBackEnd(com.vaadin.flow.data.provider.Query<OperationJournal.Row,Void> q){return rows.stream().skip(q.getOffset()).limit(q.getLimit());}
            @Override protected int sizeInBackEnd(com.vaadin.flow.data.provider.Query<OperationJournal.Row,Void> q){return rows.size();}
        });
        grid.sort(List.of(new GridSortOrder<>(grid.getColumnByKey("startedAt"),SortDirection.DESCENDING)));
        grid.addSortListener(e->{if(!loading){page=0;load(null);}});
        grid.asSingleSelect().addValueChangeListener(e->{if(!loading)selected=e.getValue()==null?null:e.getValue().key();open.setEnabled(e.getValue()!=null);event.setEnabled(e.getValue()!=null);});
        grid.addItemDoubleClickListener(e->{grid.select(e.getItem());open(false);});
        open.addClickListener(e->open(false));event.addClickListener(e->open(true));
        previous.addClickListener(e->{page--;load(null);});next.addClickListener(e->{page++;load(null);});
        allTime.addClickListener(e->{entirePeriod=true;page=0;load(null);});
        var controls=new HorizontalLayout(previous,next,open,event,allTime);controls.setWrap(true);controls.getStyle().set("flex-shrink","0");
        add(new Span("Точное совпадение: "+exactId+". При нескольких операциях выберите нужную строку. Другие фильтры исходной вкладки не применяются."),scope,controls,status,grid);
        getBody().setFlexGrow(1,grid);
        DiagnosticsViewport.track(grid,v->state.viewport(DiagnosticsState.ListId.SEARCH,v));
        if(exactId.isBlank()){status.setText("Введите код случая, operationId или Trace ID.");open.setEnabled(false);event.setEnabled(false);previous.setEnabled(false);next.setEnabled(false);allTime.setEnabled(false);}
        else load(null);
    }
    OperationJournal.Filter filter(){return new OperationJournal.Filter(entirePeriod?null:period.from(),entirePeriod?null:period.to(),OperationJournal.Mode.ALL,
            null,null,null,null,null,null,null,false,exactId,null);}
    private Sort sort(){return Sort.by(grid.getSortOrder().stream().map(o->new Sort.Order(o.getDirection()==SortDirection.ASCENDING?Sort.Direction.ASC:Sort.Direction.DESC,o.getSorted().getKey())).toList());}
    void load(OperationJournal.Key keep) {
        loading=true;
        try {
            var result=operations.search(filter(),PageRequest.of(Math.max(0,page),50,sort()));
            if(page>0&&page>=result.getTotalPages()){page=Math.max(0,result.getTotalPages()-1);result=operations.search(filter(),PageRequest.of(page,50,sort()));}
            scope.setText(entirePeriod?"Поиск за весь доступный срок. Исходный период и вкладка сохранены.":"В периоде: "+TelemetryUi.formatTime(period.from())+" — "+TelemetryUi.formatTime(period.to())+" МСК, верхняя граница не включена.");
            grid.deselectAll();rows=List.copyOf(result.getContent());grid.getDataProvider().refreshAll();selected=null;
            if(keep!=null)result.getContent().stream().filter(r->r.key().equals(keep)).findFirst().ifPresent(grid::select);
            selected=grid.asSingleSelect().getValue()==null?null:grid.asSingleSelect().getValue().key();
            previous.setEnabled(result.hasPrevious());next.setEnabled(result.hasNext());open.setEnabled(selected!=null);event.setEnabled(selected!=null);
            allTime.setVisible(!entirePeriod);
            status.setText("Найдено операций: "+result.getTotalElements()+" · Страница "+(page+1)
                    +(result.isEmpty()?". Совпадений нет. Отсутствие записи не доказывает, что действие не выполнялось. "+retentionHint:""));
        }catch(RuntimeException failure){grid.deselectAll();rows=List.of();grid.getDataProvider().refreshAll();selected=null;open.setEnabled(false);event.setEnabled(false);previous.setEnabled(false);next.setEnabled(false);
            status.setText("Поиск не выполнен. Проверьте доступность журнала и права администратора.");}
        finally {loading=false;}
    }
    private void open(boolean matchedEvent) {
        var row=grid.asSingleSelect().getValue();if(row==null)return;
        var viewport=state.viewport(DiagnosticsState.ListId.SEARCH);
        Optional<OperationDetailsView> view=matchedEvent?OperationDetailsView.openEvent(operations,row.matchedEventId(),n1Threshold,traceContext)
                :OperationDetailsView.openOperation(operations,row,n1Threshold,traceContext);
        if(view.isEmpty()){load(null);status.setText("Операция удалена или больше недоступна. Выбор снят.");return;}
        view.get().addOpenedChangeListener(e->{if(!e.isOpened())restore(row.key(),viewport);});
    }
    private void restore(OperationJournal.Key key,DiagnosticsState.Viewport viewport) {
        try {
            var located=operations.locate(filter(),sort(),key);
            if(located.isPresent()){
                page=Math.toIntExact(located.get().index()/50);load(key);DiagnosticsViewport.restore(grid,viewport);
            }else{
                boolean deleted=operations.details(key,PageRequest.of(0,1)).isEmpty();load(null);
                status.setText(deleted?"Операция удалена из журнала. Выбор снят.":"Операция больше не входит в результат поиска. Выбор снят.");
            }
        }catch(UnsupportedOperationException unsupported){load(key);DiagnosticsViewport.restore(grid,viewport);}
        catch(RuntimeException failure){status.setText("Не удалось проверить прежний выбор. Обновите поиск.");}
    }
    Grid<OperationJournal.Row> grid(){return grid;}
}
