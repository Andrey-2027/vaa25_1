package org.ip.views.admin;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import com.vaadin.flow.component.button.Button;
import org.ipro.filtergrid.DateRangeFilter;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.function.ValueProvider;

import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.core.JournalSearchService;

/**
 * Вкладка «Ошибки»: группировка одинаковых ошибок (операция + первая строка
 * текста) — «1 инцидент × N раз, первое/последнее появление» вместо плоского
 * списка. «Показать» открывает drill-down: плоский список событий группы
 * (двойной клик или кнопка — дерево операции).
 */
final class ErrorsPanel extends VerticalLayout {

    private final JournalQueryService journal;
    private final JournalSearchService search;
    private final OperationJournal operations;
    private int n1Threshold;
    void setN1Threshold(int threshold) { n1Threshold = threshold; }
    private TraceActions.Context traceActions;
    void setTraceActions(TraceActions.Context context) { traceActions=context; }

    private final Grid<JournalSearchService.ErrorGroupRow> groupGrid = new Grid<>();
    private final TextField userFilter = new TextField("Пользователь");
    private final TextField operationFilter = new TextField("Операция");
    private final TelemetryPresets presets;
    private DiagnosticsState state=new DiagnosticsState();
    private boolean sharedPeriod;
    private java.time.Instant periodFrom,periodTo;
    void setState(DiagnosticsState state){this.state=state;}
    void setPeriod(java.time.Instant from,java.time.Instant to){sharedPeriod=true;periodFrom=from;periodTo=to;presets.setVisible(false);refresh();}
    private static DiagnosticsState.ErrorKey key(JournalSearchService.ErrorGroupRow row){return new DiagnosticsState.ErrorKey(row.fingerprintVersion(),row.errorFingerprint(),row.operation());}

    ErrorsPanel(JournalQueryService journal, JournalSearchService search) {
        this(journal, search, null);
    }

    ErrorsPanel(JournalQueryService journal, JournalSearchService search, OperationJournal operations) {
        this.journal = journal;
        this.search = search;
        this.operations = operations;
        setSizeFull();
        setPadding(false);
        setSpacing(false);

        buildGroupGrid();
        DiagnosticsViewport.track(groupGrid,v->state.viewport(DiagnosticsState.ListId.ERROR_GROUPS,v));

        userFilter.setPlaceholder("часть имени…");
        userFilter.setClearButtonVisible(true);
        userFilter.setValueChangeMode(ValueChangeMode.LAZY);
        userFilter.addValueChangeListener(e -> refresh());
        operationFilter.setPlaceholder("часть имени операции…");
        operationFilter.setClearButtonVisible(true);
        operationFilter.setValueChangeMode(ValueChangeMode.LAZY);
        operationFilter.addValueChangeListener(e -> refresh());

        // Пресеты периода управляют нижней границей выборки групп. Конструктор
        // пресетов сам выставляет значение по умолчанию (Дней 7) и дергает refresh.
        DateRangeBridge bridge = new DateRangeBridge();
        this.presets = new TelemetryPresets(bridge, p -> refresh());

        Button refresh = new Button("Обновить", new Icon(VaadinIcon.REFRESH), e -> refresh());

        HorizontalLayout bar = new HorizontalLayout(presets, userFilter, operationFilter, refresh);
        bar.setAlignItems(FlexComponent.Alignment.END);
        bar.setSpacing(true);
        bar.setWrap(true);

        add(bar, groupGrid);
        setFlexGrow(1, groupGrid);
    }

    /** Мостик: пресеты не требуют полноценного DateRangeFilter — пишут в from. */
    private static final class DateRangeBridge extends DateRangeFilter<Object> {
        @Override
        public HorizontalLayout getComponent() {
            return new HorizontalLayout();
        }
    }

    private void buildGroupGrid() {
        groupGrid.setSelectionMode(Grid.SelectionMode.SINGLE);
        groupGrid.addColumn((ValueProvider<JournalSearchService.ErrorGroupRow, Object>) r -> r.count())
                .setHeader("Кол-во").setWidth("90px").setFlexGrow(0).setSortable(true);
        groupGrid.addColumn(r -> r.fingerprintVersion() == null ? "Записи журнала"
                        : r.limited() ? "Неполные сведения о причине" : "Случаи")
                .setHeader("Учёт").setAutoWidth(true);
        groupGrid.addColumn(JournalSearchService.ErrorGroupRow::distinctUsers)
                .setHeader("Польз.").setWidth("80px").setFlexGrow(0).setSortable(true);
        groupGrid.addColumn(r -> TelemetryUi.formatTime(r.firstSeen()))
                .setHeader("Первое").setAutoWidth(true);
        groupGrid.addColumn(r -> TelemetryUi.formatTime(r.lastSeen()))
                .setHeader("Последнее").setAutoWidth(true);
        groupGrid.addColumn(r -> r.operation() == null ? "—" : r.operation())
                .setHeader("Операция").setAutoWidth(true);
        groupGrid.addColumn(r -> r.summary() == null ? "—" : r.summary())
                .setHeader("Ошибка").setFlexGrow(1);

        groupGrid.addComponentColumn(row -> {
            Button show = new Button("Показать", new Icon(VaadinIcon.SEARCH));
            show.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
            show.addClickListener(e -> openDrillDown(row));
            return show;
        }).setHeader("").setWidth("110px").setFlexGrow(0);

        groupGrid.setSizeFull();
    }

    /** Drill-down: плоский список событий выбранной группы ошибок. */
    private void openDrillDown(JournalSearchService.ErrorGroupRow group) {
        groupGrid.select(group);Runnable back=returnPoint();
        List<JournalQueryService.EventRow> rows = search.errorGroupEvents(groupFilter(), group);

        Grid<JournalQueryService.EventRow> grid = new Grid<>(JournalQueryService.EventRow.class, false);
        grid.addColumn(r -> TelemetryUi.formatTime(r.startedAt())).setHeader("Время").setAutoWidth(true);
        grid.addColumn(JournalQueryService.EventRow::userId).setHeader("Пользователь");
        grid.addColumn(JournalQueryService.EventRow::operation).setHeader("Операция").setAutoWidth(true);
        grid.addColumn(r -> TelemetryUi.shortTrace(r.traceId())).setHeader("Trace ID");
        grid.addColumn(JournalQueryService.EventRow::errorMessage).setHeader("Ошибка").setFlexGrow(1);
        grid.addComponentColumn(row -> operations == null ? PayloadDialog.openButton(journal, row.id())
                : new Button("Подробности", e -> openEvent(row.id(),grid)))
                .setHeader("").setWidth("60px").setFlexGrow(0);
        grid.addItemDoubleClickListener(e -> {
            if (operations == null) PayloadDialog.open(journal, e.getItem().id());
            else openEvent(e.getItem().id(),grid);
        });
        grid.setItems(rows);
        DiagnosticsViewport.track(grid,v->state.viewport(DiagnosticsState.ListId.ERROR_EVENTS,v));
        grid.setHeightFull();

        Dialog dialog = new Dialog(grid);
        dialog.setHeaderTitle("События журнала · " + (group.summary() == null ? "Ошибка" : group.summary()));
        dialog.setWidth("1100px");
        dialog.setHeight("640px");
        Button close = new Button("Закрыть", e -> dialog.close());
        close.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        dialog.getFooter().add(close);
        dialog.addOpenedChangeListener(e->{if(!e.isOpened())back.run();});
        dialog.open();
    }

    private JournalSearchService.ErrorGroupFilter groupFilter() {
        return new JournalSearchService.ErrorGroupFilter(
                blankToNull(userFilter.getValue()),
                blankToNull(operationFilter.getValue()),
                sharedPeriod?periodFrom:presetFrom(), sharedPeriod?periodTo:null);
    }

    private void openEvent(long id,Grid<JournalQueryService.EventRow> grid){
        grid.getListDataView().getItems().filter(r->r.id()==id).findFirst().ifPresent(grid::select);
        var viewport=state.viewport(DiagnosticsState.ListId.ERROR_EVENTS);
        var opened=OperationDetailsView.openEvent(operations,id,n1Threshold,traceActions);
        opened.ifPresent(view->view.addOpenedChangeListener(e->{if(!e.isOpened()){
            var stillPresent=operations.detailsForEvent(id,org.springframework.data.domain.PageRequest.of(0,1));
            if(stillPresent.isEmpty()){grid.deselectAll();com.vaadin.flow.component.notification.Notification.show("Выбранное событие удалено из журнала. Выбор снят.");}
            DiagnosticsViewport.restore(grid,viewport);
        }}));
    }
    Runnable returnPoint(){
        var row=groupGrid.asSingleSelect().getValue();var selected=row==null?null:key(row);var viewport=state.viewport(DiagnosticsState.ListId.ERROR_GROUPS);
        var filter=groupFilter();state.errors(new DiagnosticsState.ErrorPosition(selected,filter.userId(),filter.operation(),filter.from(),filter.to(),viewport));
        return ()->{
            if(selected!=null){
                try{var current=search.errorGroups(groupFilter()).stream().filter(r->key(r).equals(selected)).findFirst();
                    if(current.isEmpty()){groupGrid.deselectAll();refresh();com.vaadin.flow.component.notification.Notification.show("Выбранная группа ошибок больше не входит в выборку или удалена. Выбор снят.");}
                }catch(RuntimeException failure){com.vaadin.flow.component.notification.Notification.show("Не удалось проверить выбранную группу ошибок.");}
            }
            DiagnosticsViewport.restore(groupGrid,viewport);
        };
    }

    private void refresh() {
        try {
            List<JournalSearchService.ErrorGroupRow> rows = search.errorGroups(groupFilter());
            groupGrid.setItems(new ListDataProvider<>(rows));
        } catch (RuntimeException e) {
            groupGrid.setItems(new ListDataProvider<>(List.of()));
            com.vaadin.flow.component.notification.Notification.show(
                    "Ошибка загрузки групп: " + e.getMessage(), 5000,
                    com.vaadin.flow.component.notification.Notification.Position.MIDDLE);
        }
    }

    /** Нижняя граница периода из активного пресета.
     *  presets == null — значение по умолчанию (последние 7 дней):
     *  конструктор пресетов дергает слушателя до присвоения поля. */
    private java.time.Instant presetFrom() {
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        if (presets == null) {
            return today.minusDays(7).atStartOfDay(ZoneId.systemDefault()).toInstant();
        }
        return switch (presets.current()) {
            case TODAY -> today.atStartOfDay(ZoneId.systemDefault()).toInstant();
            case YESTERDAY -> today.minusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant();
            case DAYS7 -> today.minusDays(7).atStartOfDay(ZoneId.systemDefault()).toInstant();
            case DAYS30 -> today.minusDays(30).atStartOfDay(ZoneId.systemDefault()).toInstant();
            case ALL -> null;
        };
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
