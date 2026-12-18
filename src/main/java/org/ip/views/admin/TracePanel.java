package org.ip.views.admin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.data.provider.SortDirection;
import com.vaadin.flow.server.streams.DownloadEvent;
import com.vaadin.flow.server.streams.DownloadHandler;

import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import org.ipro.filtergrid.jpa.JpaFilterGrid;
import org.ipro.filtergrid.FilterSpecification;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.RegistryHealth;
import org.ipro.telemetry.api.TraceService.StartAvailability;
import org.ipro.telemetry.api.TraceService.StartUnavailableException;
import org.ipro.telemetry.api.UserContext;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.ipro.telemetry.model.OperationLogEntity;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.access.AccessDeniedException;

/**
 * Вкладка «Трассировка»: master-detail браузер L2-трасс. Master — грид
 * событий TRACE (ленивый, с пресетами и фильтрами колонок через
 * FilterGrid), справа — сведения и явная кнопка общего разбора операции.
 * Дерево открывается в том же диалоге, что и из журнала. Вверху — включение/выключение окна трассировки и
 * состояние async-writer'а (self-observation).
 */
final class TracePanel extends VerticalLayout {

    private static final String WARN_TEXT =
            "Внимание: подробная трассировка собирает сервисные вызовы и SQL в пределах лимитов и влияет "
                    + "на производительность. Окно автоматически отключается по исходному сроку.";
    private static final String MISSING_TRACE = "Трасса недоступна. Возможно, истёк срок хранения. Обновите список.";

    private final JournalQueryService journal;
    private final JournalSearchService search;
    private final TraceService traceService;
    private final OperationJournal operations;
    private int n1Threshold;
    void setN1Threshold(int threshold) { n1Threshold = threshold; }

    private final TraceGrid master;
    private DiagnosticsState state=new DiagnosticsState();
    private SplitLayout split;
    private boolean restoring;
    void setState(DiagnosticsState state){this.state=state;remember();}
    private final ComboBox<Integer> minutes = new ComboBox<>("Окно (мин)");
    private final Button toggleButton = new Button();
    private final Span windowStatus = new Span();
    private final Span startUnavailable = new Span();
    private final Span healthOrigin = new Span();
    private final Span health = new Span();
    private final Span registryHealth = new Span();
    private final Span purgeStatus = new Span();
    private final VerticalLayout detailContainer = new VerticalLayout();
    private boolean personalWindowOpen;
    private java.time.Instant periodFrom;
    private java.time.Instant periodTo;
    private String exactId;
    private TraceActions administration;
    private SessionTraceTarget sessionTarget;
    private VerticalLayout generalControls;
    private boolean detailsOpen;
    boolean detailsOpen() { return detailsOpen; }
    void sessionTarget(SessionTraceTarget target) {
        sessionTarget=java.util.Objects.requireNonNull(target);
        generalControls.setVisible(false); master.getGrid().deselectAll(); clearDetail(); master.refreshAll();
    }
    void refreshPreservingPosition(java.time.Instant from, java.time.Instant to) {
        var restore=returnPoint(); setPeriod(from,to,exactId); restore.run();
    }

    TracePanel(JournalQueryService journal, JournalSearchService search, TraceService traceService) {
        this(journal, search, traceService, null);
    }

    TracePanel(JournalQueryService journal, JournalSearchService search, TraceService traceService, OperationJournal operations) {
        this.journal = journal;
        this.search = search;
        this.traceService = traceService;
        this.operations = operations;
        setSizeFull();
        setPadding(false);
        setSpacing(false);

        Specification<OperationLogEntity> traceOnly = JournalSearchService.eventTypeEq("TRACE");
        master = new TraceGrid((spec, pageable) -> search.search(periodSpecification(
                        spec == null ? traceOnly : spec.and(traceOnly)), pageable));
        master.setCompact(true);
        configureMaster();
        master.build();
        master.getGrid().getColumnByKey("traceId").setVisible(false);
        master.getGrid().setSelectionMode(Grid.SelectionMode.SINGLE);
        DiagnosticsViewport.track(master.getGrid(),v->{state.viewport(DiagnosticsState.ListId.TRACE,v);remember();});
        master.getGrid().addSortListener(e->remember());

        for (Span status : List.of(windowStatus, startUnavailable, healthOrigin, health, registryHealth, purgeStatus)) {
            status.getStyle().set("font-size", "var(--lumo-font-size-s)").set("overflow-wrap", "anywhere");
            status.setWidthFull();
        }
        windowStatus.getElement().setAttribute("role", "status");
        startUnavailable.getElement().setAttribute("role", "status");
        startUnavailable.getStyle().set("color", "var(--lumo-error-text-color)");
        health.getElement().setAttribute("role", "status");
        health.getStyle().set("color", "var(--lumo-secondary-text-color)").set("white-space", "pre-wrap");
        registryHealth.getElement().setAttribute("role", "status");
        registryHealth.getStyle().set("color", "var(--lumo-secondary-text-color)");
        purgeStatus.getElement().setAttribute("role", "status");
        generalControls=new VerticalLayout(buildControls(),windowStatus,startUnavailable,healthOrigin,health,registryHealth,purgeStatus);
        generalControls.setPadding(false); generalControls.setSpacing(false);
        VerticalLayout masterLayout = new VerticalLayout(generalControls, master);
        masterLayout.setPadding(false);
        masterLayout.setSpacing(false);
        masterLayout.setSizeFull();
        masterLayout.setFlexGrow(1, master);

        detailContainer.setPadding(false);
        detailContainer.setSizeFull();
        clearDetail();

        split = new SplitLayout(masterLayout, detailContainer);
        split.setOrientation(SplitLayout.Orientation.HORIZONTAL);
        split.setSplitterPosition(65);
        split.setSizeFull();
        split.addSplitterDragEndListener(e->remember());

        add(split);
        onShow();
    }

    void setPeriod(java.time.Instant from, java.time.Instant to, String exactId) {
        this.periodFrom = from;
        this.periodTo = to;
        this.exactId = exactId == null || exactId.isBlank() ? null : exactId.strip();
        master.refreshAll();
    }

    private Specification<OperationLogEntity> periodSpecification(Specification<OperationLogEntity> spec) {
        var result = spec.and(JournalSearchService.startedAtGte(periodFrom));
        if (sessionTarget != null) result=result.and((root,q,cb) -> cb.equal(root.get("sessionId"),sessionTarget.sessionKey().toString()));
        if(periodTo!=null)result=result.and((root,q,cb)->cb.lessThan(root.get("startedAt"),periodTo));
        if (exactId != null) {
            result = result.and((root, query, cb) -> cb.or(cb.equal(root.get("operationId"), exactId),
                    cb.equal(root.get("traceId"), exactId), cb.equal(root.get("diagnosticCode"), exactId),
                    cb.equal(root.get("occurrenceId"), exactId)));
        }
        return result;
    }

    private void configureMaster() {
        master.addComponentColumn("startedAt", "Время (МСК)", row -> {
            Span span = new Span(TelemetryUi.formatTime(row.getStartedAt()));
            span.setTitle(TelemetryUi.fullTrace(row.getTraceId()));
            return span;
        });
        master.addColumn("userId", "Пользователь", OperationLogEntity::getUserId);
        master.addColumn("operation", "Операция", row -> DiagnosticsNames.operation(row.getOperation()))
                .setAutoWidth(true).setTooltipGenerator(OperationLogEntity::getOperation);
        master.addColumn("durationMs", "Длит., мс", row -> row.getDurationMs() == null
                ? "" : String.valueOf(Math.round(row.getDurationMs())));
        master.addColumn("sqlCount", "SQL", row -> row.getSqlCount() == null
                ? "" : String.valueOf(row.getSqlCount()));
        master.addColumn("sqlTotalMs", "SQL, мс", row -> row.getSqlTotalMs() == null
                ? "" : String.valueOf(Math.round(row.getSqlTotalMs())));
        master.addColumn("traceId", "Trace ID", row -> TelemetryUi.shortTrace(row.getTraceId()))
                .setTooltipGenerator(row -> row.getTraceId() == null ? "" : row.getTraceId());

        Grid.Column<OperationLogEntity> idColumn = master.addColumn("id", "ID", row -> String.valueOf(row.getId()));
        master.getGrid().sort(List.of(new GridSortOrder<>(idColumn, SortDirection.DESCENDING)));

        master.getGrid().addSelectionListener(e -> e.getFirstSelectedItem()
                .ifPresentOrElse(row->{showDetail(row);remember();},()->{clearDetail();remember();}));
        master.getGrid().addItemDoubleClickListener(e -> openTrace(e.getItem().getId()));
    }

    private HorizontalLayout buildControls() {
        minutes.setItems(2, 5, 10);
        minutes.setValue(2);
        minutes.setWidth("120px");

        toggleButton.addClickListener(e -> toggleTrace());

        Button refresh = new Button("Обновить", new Icon(VaadinIcon.REFRESH), e -> {
            master.refreshAll();
            onShow();
        });

        Span warn = new Span(WARN_TEXT);
        warn.getStyle().set("color", "var(--lumo-error-text-color)");
        warn.getStyle().set("font-size", "var(--lumo-font-size-s)");

        HorizontalLayout controls = new HorizontalLayout(toggleButton, minutes, refresh, warn);
        controls.setAlignItems(FlexComponent.Alignment.CENTER);
        controls.setSpacing(true);
        controls.setWrap(true);
        var content=new VerticalLayout();content.setPadding(false);
        var manage=new com.vaadin.flow.component.details.Details("Управление окнами TRACE",content);
        manage.setWidthFull();manage.getStyle().set("max-height","40vh").set("overflow","auto").set("min-width","0");
        manage.addOpenedChangeListener(e->{if(e.isOpened()){
            if(administration==null){administration=new TraceActions(TracePanel.actionsContext(journal,traceService),null,null,null);content.add(administration);}
            else administration.refresh();
        }});
        controls.add(manage);
        return controls;
    }

    private void clearDetail() {
        detailContainer.removeAll();
        detailContainer.add(new Span("Выберите трассу слева, чтобы открыть подробности или скачать файл."));
    }

    private void showDetail(OperationLogEntity row) {
        detailContainer.removeAll();
        detailContainer.add(new Span(DiagnosticsNames.operation(row.getOperation())),
                new Span(TelemetryUi.formatTime(row.getStartedAt()) + " · " + row.getUserId()),
                new Span("Всего: " + PayloadTreeView.number(row.getDurationMs()) + " мс · SQL: "
                        + PayloadTreeView.number(row.getSqlCount()) + " · " + PayloadTreeView.number(row.getSqlTotalMs()) + " мс"));
        com.vaadin.flow.component.textfield.TextArea trace = new com.vaadin.flow.component.textfield.TextArea("Trace ID");
        trace.setReadOnly(true); trace.setWidthFull(); trace.setValue(TelemetryUi.fullTrace(row.getTraceId()));
        Button copy = new Button("Копировать Trace ID", e -> TelemetryUi.copyText(row.getTraceId()));
        copy.setEnabled(row.getTraceId() != null && !row.getTraceId().isBlank());
        HorizontalLayout actions = new HorizontalLayout(new Button("Открыть дерево", e -> openTrace(row.getId())));
        actions.setWrap(true);
        actions.setAlignItems(FlexComponent.Alignment.CENTER);
        HorizontalLayout downloads = new HorizontalLayout(downloadLink(row.getId(), false), downloadLink(row.getId(), true));
        downloads.setWrap(true);
        var technical=new com.vaadin.flow.component.details.Details("Технические сведения",trace,copy); technical.setWidthFull();
        detailContainer.add(actions, downloads,technical);
    }

    private void openTrace(long id) {
        if (operations != null) {
            Runnable back=returnPoint();var opened=OperationDetailsView.openEvent(operations, id, n1Threshold, TracePanel.actionsContext(journal,traceService));
            if(opened.isPresent()) { detailsOpen=true; opened.get().addOpenedChangeListener(e->{if(!e.isOpened()){detailsOpen=false;back.run();}}); }
            else back.run();
            return;
        }
        String payload = journal.tracePayloadById(id);
        if (payload == null) Notification.show(MISSING_TRACE);
        else TelemetryUi.openPayloadDialog(payload, id);
    }

    Runnable returnPoint(){
        remember();var saved=state.trace();var id=saved==null?null:saved.selectedId();
        return ()->{
            if(saved==null)return;
            restoring=true;
            try {
                if(id!=null){
                    @SuppressWarnings("unchecked") var filters=(FilterSpecification<OperationLogEntity>)saved.filters();
                    Specification<OperationLogEntity> predicate=(root,q,cb)->cb.equal(root.get("id"),id);
                    if(filters!=null)predicate=predicate.and(filters::toPredicate);
                    predicate=periodSpecification(predicate.and(JournalSearchService.eventTypeEq("TRACE")));
                    var rows=search.search(predicate,org.springframework.data.domain.PageRequest.of(0,1,saved.sort()));
                    if(rows.isEmpty()){
                        master.getGrid().deselectAll();master.refreshAll();clearDetail();
                        detailContainer.add(new Span("Выбранная TRACE удалена или больше не входит в текущую выборку. Выбор снят."));
                    }else{var current=rows.getContent().getFirst();master.getGrid().deselectAll();master.getGrid().getDataProvider().refreshItem(current);master.getGrid().select(current);showDetail(current);}
                }
                split.setSplitterPosition(saved.splitterPosition());DiagnosticsViewport.restore(master.getGrid(),saved.viewport());
            }catch(RuntimeException failure){detailContainer.add(new Span("Не удалось проверить выбранную TRACE. Обновите список."));}
            finally {restoring=false;remember();}
        };
    }
    private void remember(){
        if(restoring||master==null||split==null)return;
        var selected=master.getGrid().asSingleSelect().getValue();
        var sorting=org.springframework.data.domain.Sort.by(master.getGrid().getSortOrder().stream().map(o->new org.springframework.data.domain.Sort.Order(
                o.getDirection()==SortDirection.ASCENDING?org.springframework.data.domain.Sort.Direction.ASC:org.springframework.data.domain.Sort.Direction.DESC,o.getSorted().getKey())).toList());
        state.trace(new DiagnosticsState.TracePosition(selected==null?null:selected.getId(),sorting,periodFrom,periodTo,exactId,
                master.getQuickSearchTerm(),master.captureFilters(),state.viewport(DiagnosticsState.ListId.TRACE),split.getSplitterPosition()));
    }
    private final class TraceGrid extends JpaFilterGrid<OperationLogEntity>{
        @SuppressWarnings("unchecked") TraceGrid(java.util.function.BiFunction<Specification<OperationLogEntity>,org.springframework.data.domain.Pageable,org.springframework.data.domain.Page<OperationLogEntity>> fetch){
            super(OperationLogEntity.class,fetch);
            var original=(com.vaadin.flow.data.provider.DataProvider<OperationLogEntity,Void>)getGrid().getDataProvider();
            setDataProvider(new com.vaadin.flow.data.provider.AbstractBackEndDataProvider<OperationLogEntity,Void>(){
                @Override public Object getId(OperationLogEntity row){return row.getId()==null?row:row.getId();}
                @Override protected java.util.stream.Stream<OperationLogEntity> fetchFromBackEnd(com.vaadin.flow.data.provider.Query<OperationLogEntity,Void> q){return original.fetch(q);}
                @Override protected int sizeInBackEnd(com.vaadin.flow.data.provider.Query<OperationLogEntity,Void> q){return original.size(q);}
            });
        }
        FilterSpecification<OperationLogEntity> captureFilters(){return buildSpecification();}
        @Override protected void onFilterChanged(){super.onFilterChanged();remember();}
    }

    private Anchor downloadLink(long id, boolean json) {
        Anchor link = new Anchor();
        link.setText(json ? "Скачать JSON" : "Скачать TXT");
        link.setTarget("_blank");
        link.getElement().setAttribute("rel", "noopener");
        link.setHref(downloadTrace(id, json));
        return link;
    }

    DownloadHandler downloadTrace(long id, boolean json) {
        return TraceActions.download(actionsContext(journal,traceService),id,json);
    }

    /** Reuses this existing journal boundary for callers that only need navigation actions. */
    @org.springframework.stereotype.Component
    static final class ContextFactory {
        private final org.springframework.beans.factory.ObjectProvider<JournalQueryService> journals;
        private final org.springframework.beans.factory.ObjectProvider<TraceService> traces;
        ContextFactory(org.springframework.beans.factory.ObjectProvider<JournalQueryService> journals,
                       org.springframework.beans.factory.ObjectProvider<TraceService> traces) {
            this.journals=journals;this.traces=traces;
        }
        TraceActions.Context create(){
            var journal=journals.getIfAvailable();
            return journal==null?null:actionsContext(journal,traces.getIfAvailable());
        }
    }

    static TraceActions.Context actionsContext(JournalQueryService journal,TraceService trace) {
        return new TraceActions.Context(trace,journal::tracePayloadById,journal::exportTrace,()->{
            var h=journal.sinkHealth();
            return h==null?"Состояние записи TRACE недоступно.":"Запись в текущей JVM"
                    +(h.origin()==null?"":" · "+h.origin().instanceId()+" / "+h.origin().runId())
                    +(!h.active()?" · приёмник отключён":!h.countersAvailable()?" · счётчики недоступны":" · в очереди "+h.queueSize()+" · записано "+h.writtenEvents()+" · потеряно "+h.dropped()+" · сбоев "+h.failedBatches())
                    +(h.lastError()==null?"":"\nПоследняя ошибка записи: "+h.lastError());
        });
    }

    private void toggleTrace() {
        if (traceService == null) {
            return;
        }
        if (traceService.addressedTracingEnabled()) {
            Notification.show("Управление TRACE доступно в карточке сеанса на вкладке «Сейчас в системе»."); return;
        }
        String user = UserContext.defaultInstance().currentUsername();
        try {
        if (personalWindowOpen) {
            traceService.stopTrace(user);
            Notification.show("Трассировка отключена для " + user, 3000, Notification.Position.MIDDLE);
        } else {
            int value = minutes.getValue() == null ? 2 : minutes.getValue();
            try {
                traceService.startTrace(user, value);
                Notification.show("Окно TRACE открыто на " + value + " мин для " + user + ". Сохранение трассы проверяется отдельно.",
                        3000, Notification.Position.MIDDLE);
            } catch (StartUnavailableException e) {
                Notification.show(unavailableMessage(e.availability()), 3000, Notification.Position.MIDDLE);
            }
        }
        } catch (AccessDeniedException denied) {
            Notification.show("Недостаточно прав для управления этим окном TRACE.");
        } catch (RuntimeException unavailable) {
            Notification.show("Команда TRACE не выполнена. Проверьте доступность БД.");
        }
        refreshTraceControls();
    }

    private void refreshTraceControls() {
        String user = UserContext.defaultInstance().currentUsername();
        List<TraceService.TraceWindow> windows = traceService == null ? List.of() : traceService.activeTraces();
        personalWindowOpen = windows.stream().anyMatch(window -> user.equals(window.userId()));
        boolean globalWindowOpen = windows.stream().anyMatch(window -> TraceService.ALL_USERS.equals(window.userId()));
        String unavailable = traceService == null ? "Запуск TRACE недоступен. Телеметрия выключена."
                : unavailableMessage(traceService.startAvailability());
        startUnavailable.setText(unavailable);
        startUnavailable.setVisible(!unavailable.isEmpty());
        toggleButton.setEnabled(personalWindowOpen || unavailable.isEmpty());
        minutes.setEnabled(!personalWindowOpen && unavailable.isEmpty());
        if (traceService != null && traceService.addressedTracingEnabled()) {
            toggleButton.setEnabled(false); minutes.setEnabled(false);
            startUnavailable.setText("Управление TRACE — в карточке сеанса на вкладке «Сейчас в системе».");
            startUnavailable.setVisible(true);
        }

        if (traceService == null) {
            windowStatus.setText("Состояние окна TRACE недоступно.");
        } else {
            windowStatus.setText("Окно TRACE для " + user + (personalWindowOpen ? " открыто" : " закрыто")
                    + (globalWindowOpen ? " · действует окно для всех пользователей" : ""));
        }
        if (personalWindowOpen) {
            toggleButton.setText("Отключить трассировку (" + user + ")");
            toggleButton.setIcon(new Icon(VaadinIcon.CLOSE_CIRCLE_O));
            toggleButton.addThemeVariants(ButtonVariant.LUMO_ERROR);
        } else {
            toggleButton.setText("Включить трассировку");
            toggleButton.setIcon(new Icon(VaadinIcon.BUG));
            toggleButton.removeThemeVariants(ButtonVariant.LUMO_ERROR);
        }
    }

    private static String unavailableMessage(StartAvailability availability) {
        return switch (availability) {
            case AVAILABLE -> "";
            case DATABASE_JOURNAL_DISABLED -> "Запуск TRACE недоступен. Запись в журнал БД выключена (ipro.telemetry.db-journal=false).";
            case EVENT_SINK_UNAVAILABLE -> "Запуск TRACE недоступен. Приёмник записи событий отключён или работает как заглушка.";
            case DATABASE_TIME_UNAVAILABLE -> "Запуск TRACE недоступен. Не удалось получить актуальное время БД.";
        };
    }

    private void refreshHealth() {
        healthOrigin.setText("Запись телеметрии в этой JVM");
        try {
            JournalQueryService.SinkHealth h = journal.sinkHealth();
            if (h.origin() != null) {
                healthOrigin.setText("Запись телеметрии в этой JVM · экземпляр (instanceId) " + h.origin().instanceId()
                        + " · запуск (runId) " + h.origin().runId());
            }
            if (!h.active()) {
                health.setText("Приёмник записи отключён");
            } else if (!h.countersAvailable()) {
                health.setText("Приёмник записи включён · счётчики недоступны");
            } else {
                health.setText("В очереди " + h.queueSize()
                        + " · записано событий " + h.writtenEvents()
                        + " · потеряно " + h.dropped()
                        + " · сбоев записи " + h.failedBatches()
                        + (h.lastError() == null ? "" : "\nПоследняя ошибка записи " + h.lastError()));
            }
        } catch (RuntimeException e) {
            health.setText("Состояние записи недоступно");
        }
    }

    private void refreshPurgeStatus() {
        var status = journal.tracePurgeStatus();
        if (status == null || status.retentionHours() <= 0) {
            purgeStatus.setText("Автоматическая очистка TRACE отключена.");
            return;
        }
        String last = status.lastSuccessAt() == null ? "ожидается" : TelemetryUi.formatTime(status.lastSuccessAt()) + " МСК";
        purgeStatus.setText("Хранение TRACE: " + status.retentionHours() + " ч · последняя успешная очистка: " + last
                + " · удалено за последний проход: " + status.deletedInLastRun()
                + (status.lastError() == null ? "" : " · сбой последнего прохода: " + status.lastError()));
    }

    private void refreshRegistryHealth() {
        RegistryHealth reading = journal.registryHealth();
        var state = reading == null ? RegistryHealth.State.DISABLED : reading.state();
        String text = switch (state) {
            case DISABLED -> "Реестр JVM выключен";
            case STARTING -> "Реестр JVM · ожидается первая публикация";
            case ONLINE -> "Реестр JVM · связь с БД есть";
            case STALE -> "Реестр JVM · сведения устарели";
            case UNAVAILABLE -> "Реестр JVM · ошибка обмена с БД";
        };
        if (reading != null && reading.lastPublishedAt() != null) {
            text += " · последняя публикация " + TelemetryUi.formatTime(reading.lastPublishedAt())
                    + " МСК · " + reading.age().toSeconds() + " с назад";
        }
        if (reading != null && reading.error() != null) {
            text += " · " + reading.error();
        }
        registryHealth.setText(text);
    }

    /** Вызывается при каждом показе вкладки (см. DiagnosticsView). */
    void onShow() {
        refreshTraceControls();
        refreshHealth();
        refreshRegistryHealth();
        refreshPurgeStatus();
    }
}
