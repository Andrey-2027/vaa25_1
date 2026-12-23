package org.ip.views.admin;

import com.vaadin.flow.component.dependency.CssImport;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.spring.annotation.SpringComponent;
import java.util.List;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.ipro.form.link.FormRouteCatalog;
import org.ipro.form.DialogForm;
import org.ipro.form.link.FormRouteOpener;
import org.ipro.form.spi.WorkspaceGateway;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * «Диагностика» (отдельный вид, этап разделения Администрирования): журнал
 * телеметрии (FilterGrid + пагинация + пресеты + цвета уровней + клик по
 * Trace ID), группировка ошибок, браузер трасс (master-detail), агрегаты
 * perf_stats и история изменений (field-аудит). Сюда же переезжают вкладки
 * телеметрии из прежнего AdminView.
 */
@SpringComponent
@Scope("prototype")
@CssImport("./styles/telemetry-grid.css")
public class DiagnosticsView extends VerticalLayout {

    private final JournalQueryService journal;
    private final JournalSearchService search;
    private final FieldHistory fieldAudit;
    private final TraceService traceService;
    private final OperationJournal operations;
    private final DiagnosticsState state = new DiagnosticsState();
    private boolean built;
    @org.springframework.beans.factory.annotation.Value("${ipro.telemetry.n1-threshold:5}")
    private int n1Threshold;

    private final VerticalLayout journalTab = new VerticalLayout();
    private final VerticalLayout presenceTab = new VerticalLayout();
    private final VerticalLayout errorsTab = new VerticalLayout();
    private final VerticalLayout traceTab = new VerticalLayout();
    private final VerticalLayout aggregatesTab = new VerticalLayout();
    private final VerticalLayout historyTab = new VerticalLayout();

    private JournalPanel journalPanel;
    private RegistryReader registryReader;
    @Autowired void configureRegistryReader(java.util.Optional<RegistryReader> reader) { registryReader = reader.orElse(null); }
    private PresencePanel presencePanel;
    private MaintenancePolicyService maintenancePolicy;
    @Autowired void configureMaintenancePolicy(java.util.Optional<MaintenancePolicyService> service) { maintenancePolicy = service.orElse(null); }
    private org.ipro.telemetry.api.SessionTerminationService sessionTermination;
    @Autowired void configureSessionTermination(java.util.Optional<org.ipro.telemetry.api.SessionTerminationService> service) { sessionTermination = service.orElse(null); }
    @org.springframework.beans.factory.annotation.Value("${ipro.telemetry.registry.stale-after:60s}")
    private String presenceStaleAfter = "60s";
    @org.springframework.beans.factory.annotation.Value("${ipro.telemetry.registry.idle-after:5m}")
    private String presenceIdleAfter = "5m";
    private TracePanel tracePanel;
    private SessionTracesPanel sessionTracePanel;
    private Runnable traceReturnPoint() { return sessionTracePanel == null ? tracePanel.returnPoint() : sessionTracePanel.returnPoint(); }
    private HistoryWorkspace historyPanel;
    private FormRouteCatalog historyRoutes;
    private FormRouteOpener historyOpener;
    private WorkspaceGateway historyWorkspaceGateway;
    @Autowired void configureHistoryWorkspace(WorkspaceGateway workspace){historyWorkspaceGateway=workspace;}
    @Autowired void configureHistoryNavigation(FormRouteCatalog routes,FormRouteOpener opener){historyRoutes=routes;historyOpener=opener;}
    private HistoryLabels historyLabels=new HistoryLabels();
    @Autowired void configureHistoryLabels(jakarta.persistence.EntityManagerFactory factory){historyLabels=HistoryLabels.from(factory);}
    private final java.util.Map<DiagnosticsState.Tab,Runnable> returnPoints=new java.util.EnumMap<>(DiagnosticsState.Tab.class);

    public DiagnosticsView(@Autowired JournalQueryService journal,
                           @Autowired JournalSearchService search,
                           @Autowired FieldHistory fieldAudit,
                           @Autowired java.util.Optional<TraceService> traceServiceOpt,
                           @Autowired OperationJournal operations) {
        this.journal = journal;
        this.search = search;
        this.fieldAudit = fieldAudit;
        this.traceService = traceServiceOpt.orElse(null);
        this.operations = operations;
        setSizeFull();
        addClassName("tl-diagnostics");
        setPadding(true);
        setSpacing(true);
    }

    @Override
    protected void onAttach(com.vaadin.flow.component.AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        if (isAdmin()) {
            buildUi();
        } else {
            add(new H3("Доступно только администратору"));
        }
    }

    private boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()));
    }

    private void buildUi() {
        if (built) return;
        built = true;
        add(new H3("Диагностика — журнал телеметрии"));

        Tab journalItem = new Tab(new Span("Журнал"), new Icon(VaadinIcon.LIST_SELECT));
        Tab presenceItem = new Tab(new Span("Сейчас в системе"), new Icon(VaadinIcon.USERS));
        Tab errorsItem = new Tab(new Span("Ошибки"), new Icon(VaadinIcon.WARNING));
        Tab traceItem = new Tab(new Span("Трассировка"), new Icon(VaadinIcon.BUG));
        Tab aggregatesItem = new Tab(new Span("Агрегаты"));
        Tab historyItem = new Tab(new Span("История изменений"), new Icon(VaadinIcon.CLOCK));
        Tabs tabs = new Tabs(journalItem, presenceItem, errorsItem, traceItem, aggregatesItem, historyItem);
        add(tabs);

        journalPanel = new JournalPanel(operations, state);
        presencePanel = new PresencePanel(registryReader,
                org.springframework.boot.convert.DurationStyle.detectAndParse(presenceStaleAfter),
                org.springframework.boot.convert.DurationStyle.detectAndParse(presenceIdleAfter));
        presencePanel.configureTermination(sessionTermination);
        presencePanel.configureMaintenance(maintenancePolicy);
        ErrorsPanel errorsPanel = new ErrorsPanel(journal, search, operations);
        tracePanel = new TracePanel(journal, search, traceService, operations);
        journalPanel.setN1Threshold(n1Threshold);
        errorsPanel.setN1Threshold(n1Threshold);
        tracePanel.setN1Threshold(n1Threshold);
        var traceActions=TracePanel.actionsContext(journal,traceService);
        presencePanel.configureTrace(traceService, operations, target -> {
            if (isAdmin()) OperationDetailsView.openTrace(operations, target.sessionKey(), target.windowId(), target.eventId(), n1Threshold, traceActions);
        });
        presencePanel.onJournal(scope -> {
            if (!isAdmin()) return;
            var localState = new DiagnosticsState(); localState.period(presencePanel.journalPeriod(java.time.Clock.systemUTC()));
            var scoped = new JournalPanel(operations, localState, scope); scoped.setN1Threshold(n1Threshold); scoped.setTraceActions(traceActions);
            var dialog = new DialogForm<Void>("Журнал выбранного адресата");
            dialog.withoutOk(); dialog.setEnterIsOk(false); dialog.setWidth("min(1200px, 96vw)"); dialog.setHeight("min(720px, 94vh)");
            dialog.getBody().setSizeFull();dialog.addClassName("tl-scoped-journal-dialog");
            var address = new Span(scope.operationId()!=null ? "Операция · "+scope.operationId()
                    : scope.sessionKey()!=null ? "Сеанс · "+scope.user() : scope.user()!=null ? "Пользователь · "+scope.user() : "JVM · "+scope.instanceId());
            address.addClassName("tl-journal-address");address.setTitle(journalScopeLabel(scope));
            var help = new Span("ⓘ");help.setTitle("Показаны сохранённые события. Отсутствие записи не означает, что операция не выполнялась. "+journalScopeLabel(scope));
            help.getElement().setAttribute("aria-label","О сохранённых событиях и точном адресате");
            var period = new DiagnosticsHeader(localState, value -> scoped.refresh());period.compactPeriodOnly();
            var toolbar = new com.vaadin.flow.component.orderedlayout.HorizontalLayout(address,help,period);
            toolbar.addClassName("tl-scoped-journal-toolbar");toolbar.setWidthFull();toolbar.setAlignItems(Alignment.CENTER);toolbar.setFlexGrow(1,period);
            dialog.add(toolbar,scoped);
            dialog.getBody().setFlexGrow(1, scoped);
            dialog.addOpenedChangeListener(event -> { if (!event.isOpened()) presencePanel.onShow(); }); dialog.open();
        });
        journalPanel.setTraceActions(traceActions);errorsPanel.setTraceActions(traceActions);
        historyPanel = new HistoryWorkspace(fieldAudit,state,historyLabels,new HistoryNavigation(operations,historyRoutes,historyOpener,n1Threshold,traceActions));
        if(historyWorkspaceGateway!=null)historyPanel.bindWorkspace(historyWorkspaceGateway);
        var header = new DiagnosticsHeader(state, period -> {
            journalPanel.refresh();
            historyPanel.refresh();
            tracePanel.setPeriod(period.from(), period.to(), state.exactId());
            errorsPanel.setPeriod(period.from(),period.to());
        });
        header.onSearch(term->{
            Runnable back=switch(state.tab()){case JOURNAL->journalPanel.returnPoint();case TRACE->traceReturnPoint();case ERRORS->errorsPanel.returnPoint();case HISTORY->historyPanel.returnPoint();default->()->{};};
            String retention="";
            try{var status=journal.tracePurgeStatus();if(status!=null&&status.retentionHours()>0)
                retention="Срок хранения TRACE: "+status.retentionHours()+" ч. Удаление конкретной операции по этому коду не подтверждено.";}
            catch(RuntimeException ignored){retention="Срок хранения сейчас недоступен.";}
            var searchDialog=new DiagnosticsSearchDialog(operations,state,term,n1Threshold,traceActions,retention);
            searchDialog.addOpenedChangeListener(e->{if(!e.isOpened())back.run();});searchDialog.open();
        });
        add(header);
        historyPanel.onMode(lane->{header.syncPeriod();header.setVisible(!lane);});
        tracePanel.setPeriod(state.period().from(), state.period().to(), state.exactId());
        tracePanel.setState(state);errorsPanel.setState(state);
        errorsPanel.setPeriod(state.period().from(),state.period().to());
        AggregatesPanel aggregatesPanel = new AggregatesPanel(journal);


        journalTab.add(journalPanel);
        presenceTab.add(presencePanel);
        presenceTab.getStyle().set("min-height", "0").set("min-width", "0");
        errorsTab.add(errorsPanel);
        traceTab.add(tracePanel);
        aggregatesTab.add(aggregatesPanel);
        historyTab.add(historyPanel);
        for (VerticalLayout tab : List.of(journalTab, presenceTab, errorsTab, traceTab, aggregatesTab, historyTab)) {
            tab.setSizeFull();
            tab.setPadding(false);
        }

        add(journalTab, presenceTab, errorsTab, traceTab, aggregatesTab, historyTab);
        show(journalTab);

        tabs.addSelectedChangeListener(e -> {
            Runnable before=switch(state.tab()){case JOURNAL->journalPanel.returnPoint();case TRACE->traceReturnPoint();case ERRORS->errorsPanel.returnPoint();case HISTORY->historyPanel.returnPoint();default->()->{};};
            returnPoints.put(state.tab(),before);
            if (sessionTracePanel != null) sessionTracePanel.active(e.getSelectedTab() == traceItem);
            presencePanel.active(e.getSelectedTab() == presenceItem);
            if (e.getSelectedTab() == presenceItem) {
                state.tab(DiagnosticsState.Tab.PRESENCE);
                show(presenceTab);
                presencePanel.onShow();
            } else if (e.getSelectedTab() == errorsItem) {
                state.tab(DiagnosticsState.Tab.ERRORS);
                show(errorsTab);
            } else if (e.getSelectedTab() == traceItem) {
                state.tab(DiagnosticsState.Tab.TRACE);
                show(traceTab);
                tracePanel.onShow();
            } else if (e.getSelectedTab() == aggregatesItem) {
                state.tab(DiagnosticsState.Tab.AGGREGATES);
                show(aggregatesTab);
            } else if (e.getSelectedTab() == historyItem) {
                state.tab(DiagnosticsState.Tab.HISTORY);
                show(historyTab);
            } else {
                state.tab(DiagnosticsState.Tab.JOURNAL);
                show(journalTab);
            }
            header.setVisible(state.tab() != DiagnosticsState.Tab.PRESENCE && !(state.tab() == DiagnosticsState.Tab.TRACE && sessionTracePanel != null));
            setClassName("tl-diagnostics-presence",state.tab() == DiagnosticsState.Tab.PRESENCE);
            var restore=returnPoints.get(state.tab());if(restore!=null)restore.run();
            if(state.tab()==DiagnosticsState.Tab.HISTORY)historyPanel.onShow();
            header.syncPeriod();
        });
        presencePanel.onSessionTraces(target -> {
            if (!isAdmin()) return;
            if (sessionTracePanel != null) { sessionTracePanel.active(false); traceTab.remove(sessionTracePanel); }
            returnPoints.remove(DiagnosticsState.Tab.TRACE);
            sessionTracePanel=new SessionTracesPanel(target,journal,search,traceService,operations,n1Threshold,
                    presencePanel.journalPeriod(java.time.Clock.systemUTC()),() -> tabs.setSelectedTab(presenceItem),() -> {
                        if (sessionTracePanel != null) { sessionTracePanel.active(false); traceTab.remove(sessionTracePanel); sessionTracePanel=null; }
                        returnPoints.remove(DiagnosticsState.Tab.TRACE); tracePanel.setVisible(true); header.setVisible(true); tracePanel.onShow();
                    });
            tracePanel.setVisible(false); traceTab.add(sessionTracePanel); traceTab.setFlexGrow(1,sessionTracePanel);
            tabs.setSelectedTab(traceItem); sessionTracePanel.active(true); header.setVisible(false);
        });
    }

    private void show(VerticalLayout active) {
        for (VerticalLayout tab : List.of(journalTab, presenceTab, errorsTab, traceTab, aggregatesTab, historyTab)) {
            tab.setVisible(tab == active);
        }
    }
    private static String journalScopeLabel(OperationJournal.Scope scope) {
        var parts = new java.util.ArrayList<String>();
        if (scope.user() != null) parts.add("Пользователь: " + scope.user());
        if (scope.sessionKey() != null) parts.add("Сеанс: " + scope.sessionKey());
        if (scope.instanceId() != null) parts.add("Экземпляр: " + scope.instanceId());
        if (scope.runId() != null) parts.add("Запуск JVM: " + scope.runId());
        if (scope.operationId() != null) parts.add("Операция: " + scope.operationId());
        return String.join(" · ", parts);
    }
}
