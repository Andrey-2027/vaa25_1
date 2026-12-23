package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.data.provider.DataProviderWrapper;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.SortDirection;
import com.vaadin.flow.function.ValueProvider;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.LocalDate;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.ipro.filtergrid.TextFilter;
import org.ipro.filtergrid.inmemory.InMemoryFilterGrid;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.RegistryOperations;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** Two flat views of one bounded registry snapshot; all grid operations stay in memory. */
final class PresencePanel extends VerticalLayout {
    record SessionRow(RegistryReader.Session value, RegistryReader.Instance owner, String state,
                      String loginAt, String lastActionAt, String lastBrowserAt, String publishedAt,
                      String publicationAge, Long publicationAgeMs, String actionAge, Long actionAgeMs,
                      String traceState, String traceSource) {
        SessionRow(RegistryReader.Session value, RegistryReader.Instance owner) {
            this(value, owner, null);
        }
        SessionRow(RegistryReader.Session value, RegistryReader.Instance owner, java.time.Instant readAt) {
            this(value, owner, readAt, PresenceTraceState.disabled());
        }
        SessionRow(RegistryReader.Session value, RegistryReader.Instance owner, java.time.Instant readAt, PresenceTraceState trace) {
            this(value, owner, sessionState(value.state()), time(value.loginAt()), time(value.lastActionAt()),
                    time(value.lastBrowserAt()), time(value.publishedAt()), PresenceDetails.age(value.publishedAt(),readAt),
                    PresenceDetails.ageMillis(value.publishedAt(),readAt), PresenceDetails.age(value.lastActionAt(),readAt),
                    PresenceDetails.ageMillis(value.lastActionAt(),readAt), trace.status(), trace.source());
        }
    }
    record InstanceRow(RegistryReader.Instance value, String state, String heartbeatAt, String publicationAge, Long publicationAgeMs,
                       Integer queueDepth, Long droppedEvents, Long writeErrors) {
        InstanceRow(RegistryReader.Instance value, java.time.Instant readAt) { this(value, instanceState(value.state()), time(value.heartbeatAt()),
                PresenceDetails.age(value.heartbeatAt(),readAt),PresenceDetails.ageMillis(value.heartbeatAt(),readAt),
                value.capabilities().contains("WRITER_COUNTERS") ? value.queueDepth() : null,
                value.capabilities().contains("WRITER_COUNTERS") ? value.droppedEvents() : null,
                value.capabilities().contains("WRITER_COUNTERS") ? value.writeErrors() : null); }
    }
    private record FilterValue(TextFilter.FilterMode mode, String text) { }
    private record SortValue(String key, SortDirection direction) { }
    private static final class ListPosition {
        UUID key;
        double divider = 58;
        boolean expanded;
        boolean cleared;
    }

    private final RegistryReader reader;
    private final Tab sessionsTab = new Tab("Сеансы (0)");
    private final Tab instancesTab = new Tab("Экземпляры JVM (0)");
    private final Tabs lists = new Tabs(sessionsTab, instancesTab);
    private final Span totals = new Span();
    private final Span readTime = new Span();
    private final Span shown = new Span();
    private final Span notice = new Span();
    private final ComboBox<RegistryReader.Mode> mode = new ComboBox<>();
    private final DatePicker from = date("С (МСК)"), to = date("По включительно (МСК)");
    private final Span pendingScope = new Span();
    private final VerticalLayout master = new VerticalLayout();
    private final SplitLayout split = new SplitLayout();
    private final Span selectedTitle = new Span(), selectedIdentity = new Span(), selectedStatus = new Span();
    private final Button copyKey = new Button("Копировать ключ", event -> copySelectedKey());
    private final Button expand = new Button("Развернуть", event -> toggleExpanded());
    private final PresenceDetails details;
    private final java.time.Duration staleAfter;
    private TraceService traceService;
    private MaintenanceControlBar maintenance;
    private java.util.function.Consumer<SessionTraceTarget> traceListNavigation;
    private PresenceTracePanel tracePanel;
    private SessionTerminationPanel terminationPanel;
    private org.ipro.telemetry.api.SessionTerminationService terminationService;
    private long snapshotNanos;
    private boolean active;
    private Map<String,TraceService.Window> requestedWindows = Map.of();
    private boolean traceSettingsAvailable;
    private long snapshotGeneration;
    private java.util.function.Consumer<OperationJournal.Scope> journalNavigation;
    private final ListPosition sessionPosition = new ListPosition(), instancePosition = new ListPosition();
    private FlatGrid<SessionRow> sessions;
    private FlatGrid<InstanceRow> instances;
    private RegistryReader.Snapshot snapshot;
    private boolean attempted;
    private boolean showingSessions = true;
    private boolean rebuilding;
    private boolean restoringSelection;
    private boolean snapshotCurrent;

    PresencePanel(RegistryReader reader) {
        this(reader, java.time.Duration.ofSeconds(60), java.time.Duration.ofMinutes(5));
    }
    PresencePanel(RegistryReader reader, java.time.Duration staleAfter, java.time.Duration idleAfter) {
        this.reader = reader;
        this.staleAfter = staleAfter;
        details = new PresenceDetails(staleAfter, idleAfter, new PresenceDetails.Actions() {
            public void journal(UUID key, boolean session, boolean userOnly, String operationId) { openJournal(key, session, userOnly, operationId); }
            public void owner(UUID key) { showOwner(key); }
        });
        setSizeFull(); setPadding(false); setSpacing(false);
        addClassName("tl-presence");
        var refresh = new Button("Обновить", event -> refresh());
        refresh.addThemeVariants(ButtonVariant.LUMO_SMALL);
        var toolbar = new HorizontalLayout(totals, shown, readTime);
        toolbar.addClassName("tl-presence-toolbar");
        toolbar.setAlignItems(Alignment.CENTER); toolbar.setWidthFull();
        notice.addClassName("tl-presence-notice"); notice.getElement().setAttribute("role", "status");
        mode.setItems(RegistryReader.Mode.values()); mode.setValue(RegistryReader.Mode.CURRENT);
        mode.setItemLabelGenerator(value -> value == RegistryReader.Mode.CURRENT ? "Текущие" : "За период");
        mode.setAriaLabel("Состав списка");
        mode.setTooltipText("Текущие — незавершённые записи, не скрытые по давности. За период — последние сохранённые сведения, включая завершённые; это не состояние системы на прошлую дату.");
        mode.setWidth("145px"); mode.setAllowCustomValue(false);
        var today = LocalDate.now(TelemetryUi.ZONE); from.setValue(today); to.setValue(today);
        from.setVisible(false); to.setVisible(false);
        var scope = new HorizontalLayout(lists, mode, from, to, refresh); scope.setWidthFull(); scope.setWrap(true);
        scope.setAlignItems(Alignment.END); scope.addClassName("tl-presence-toolbar");
        scope.addClassName("tl-presence-controls");
        pendingScope.addClassName("tl-presence-notice");
        mode.addValueChangeListener(event -> {
            boolean retained = event.getValue() == RegistryReader.Mode.RETAINED;
            from.setVisible(retained); to.setVisible(retained); scopeChanged();
        });
        from.addValueChangeListener(event -> scopeChanged()); to.addValueChangeListener(event -> scopeChanged());
        shown.addClassName("tl-presence-count");
        master.setSizeFull(); master.setPadding(false); master.setSpacing(false);
        var inspector = new VerticalLayout(selectedTitle, selectedIdentity, selectedStatus, new HorizontalLayout(copyKey, expand), details);
        selectedIdentity.setVisible(false);
        inspector.setSizeFull(); inspector.addClassName("tl-presence-inspector");
        for (var button : List.of(copyKey, expand)) button.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        split.addToPrimary(master); split.addToSecondary(inspector); split.setSizeFull(); split.addClassName("tl-presence-split");
        split.addSplitterDragEndListener(event -> saveDivider());
        add(scope, pendingScope, notice, split, toolbar); setFlexGrow(1, split);
        replaceRows(List.of(), List.of());
        lists.addSelectedChangeListener(event -> {
            if (!isAdmin()) { deny(); return; }
            saveDivider(); showingSessions = lists.getSelectedTab() == sessionsTab;
            showList();
        });
        notice.setText("Нажмите «Обновить», чтобы прочитать реестр.");
    }

    void onShow() {
        if (!isAdmin()) { deny(); return; }
        if (!attempted) refresh();
        else { if (maintenance != null) maintenance.refresh(); saveDivider(); showList(); }
    }

    void configureMaintenance(MaintenancePolicyService service) {
        maintenance = new MaintenanceControlBar(service, staleAfter);
        addComponentAtIndex(0, maintenance);
    }

    void refresh() {
        if (!isAdmin()) { deny(); return; }
        if (maintenance != null) maintenance.refresh();
        saveDivider();
        attempted = true;
        if (reader == null) {
            clear("Реестр недоступен: подсистема телеметрии отключена.");
            return;
        }
        final RegistryReader.Request request;
        try { request = requestedScope(); }
        catch (RuntimeException invalid) { failed("Укажите корректные даты периода: «С» и «По»."); return; }
        try {
            long readStartedNanos = System.nanoTime();
            var next = reader.read(request);
            if (next.availability() == RegistryReader.Availability.DISABLED) {
                clear("Реестр отключён.");
                return;
            }
            var owners = next.instances().stream().collect(Collectors.toMap(RegistryReader.Instance::runId, Function.identity()));
            snapshotGeneration++;
            traceSettingsAvailable = false; requestedWindows = Map.of();
            if (tracePanel != null) {
                try {
                    requestedWindows = traceService.requestedWindows().stream().collect(Collectors.toUnmodifiableMap(window -> window.scope().key(), Function.identity()));
                    traceSettingsAvailable = true;
                } catch (AccessDeniedException denied) { throw denied; }
                catch (RuntimeException unavailable) { /* Registry remains usable; TRACE is explicitly unknown. */ }
            }
            var sessionRows = next.sessions().stream()
                    .map(value -> new SessionRow(value, owners.get(value.runId()), next.readAt(), tracePanel == null ? PresenceTraceState.disabled()
                            : PresenceTraceState.resolve(value, owners.get(value.runId()), next.readAt(), staleAfter, requestedWindows, traceSettingsAvailable))).toList();
            var instanceRows = next.instances().stream().map(value -> new InstanceRow(value, next.readAt())).toList();
            snapshot = next;
            snapshotNanos = readStartedNanos;
            snapshotCurrent = true;
            if (maintenance != null) maintenance.snapshot(next, snapshotNanos);
            replaceRows(sessionRows, instanceRows);
            readTime.setText("Снимок: " + TelemetryUi.formatTime(next.readAt()) + " · " + scopeLabel(request));
            totals.setText("Пользователи: " + next.userCount() + " · сеансы: " + next.sessions().size()
                    + " · экземпляры JVM: " + next.instances().size());
            notice.setText(next.instances().isEmpty() && next.sessions().isEmpty()
                    ? request.mode() == RegistryReader.Mode.CURRENT ? "Нет незавершённых записей, видимых по давности."
                    : "За выбранный период записей нет." : "");
            scopeChanged();
        } catch (AccessDeniedException denied) {
            deny();
        } catch (RegistryReader.LimitExceededException overflow) {
            failed("Превышен общий предел снимка: " + overflow.maximumRows()
                    + " строк. Для чтения требуется более узкий период.");
        } catch (RuntimeException unavailable) {
            failed("Не удалось обновить реестр. Повторите чтение позже.");
        }
    }

    private void replaceRows(List<SessionRow> sessionRows, List<InstanceRow> instanceRows) {
        rebuilding = true;
        try {
            var oldSessions = sessions; var oldInstances = instances;
            sessions = new FlatGrid<>(SessionRow.class, sessionRows, row -> row.value().sessionKey(), this::filtersChanged);
            sessions.column("userId", "value.userId", "Пользователь", row -> row.value().userId(), 150);
            sessions.column("state", "state", "Состояние", SessionRow::state, 110);
            sessions.column("activeForm", "value.activeForm", "Активная форма", row -> row.value().activeForm(), 180);
            sessions.column("runningCount", "value.runningCount", "Операций", row -> row.value().runningCount(), 95);
            if (tracePanel != null) {
                sessions.column("traceState", "traceState", "TRACE", SessionRow::traceState, 210);
                sessions.column("traceSource", "traceSource", "Область TRACE", SessionRow::traceSource, 140);
            }
            sessions.column("publicationAge", "publicationAgeMs", "publicationAge", "Давность сведений", SessionRow::publicationAge, 155);
            sessions.column("actionAge", "actionAgeMs", "actionAge", "Давность действия", SessionRow::actionAge, 155);
            sessions.column("computer", "owner.computer", "Компьютер", row -> row.owner().computer(), 170);
            sessions.column("instanceId", "owner.instanceId", "Экземпляр", row -> row.owner().instanceId(), 190);
            sessions.column("loginAt", "value.loginAt", "loginAt", "Вход", SessionRow::loginAt, 190);
            sessions.column("lastActionAt", "value.lastActionAt", "lastActionAt", "Последнее действие", SessionRow::lastActionAt, 190);
            sessions.column("lastBrowserAt", "value.lastBrowserAt", "lastBrowserAt", "Ответ браузера", SessionRow::lastBrowserAt, 190);
            sessions.column("publishedAt", "value.publishedAt", "publishedAt", "Сведения сеанса", SessionRow::publishedAt, 190);
            sessions.column("sessionKey", "value.sessionKey", "Ключ сеанса", row -> row.value().sessionKey(), 310);
            sessions.build();
            sessions.getGrid().getColumnByKey("sessionKey").setVisible(false);

            instances = new FlatGrid<>(InstanceRow.class, instanceRows, row -> row.value().runId(), this::filtersChanged);
            instances.column("instanceId", "value.instanceId", "Экземпляр", row -> row.value().instanceId(), 190);
            instances.column("kind", "value.kind", "Среда", row -> row.value().kind(), 95);
            instances.column("computer", "value.computer", "Компьютер", row -> row.value().computer(), 170);
            instances.column("state", "state", "Состояние", InstanceRow::state, 150);
            instances.column("publicationAge", "publicationAgeMs", "publicationAge", "Давность сведений", InstanceRow::publicationAge, 155);
            instances.column("build", "value.build", "Сборка", row -> row.value().build(), 190);
            instances.column("heartbeatAt", "value.heartbeatAt", "heartbeatAt", "Сведения JVM", InstanceRow::heartbeatAt, 190);
            instances.column("runningCount", "value.runningCount", "Операций без сеанса", row -> row.value().runningCount(), 160);
            instances.column("queueDepth", "queueDepth", "Очередь", row -> row.queueDepth() == null ? "Нет покрытия" : row.queueDepth(), 105);
            instances.column("writeErrors", "writeErrors", "Ошибки записи", row -> row.writeErrors() == null ? "Нет покрытия" : row.writeErrors(), 140);
            instances.column("droppedEvents", "droppedEvents", "Потери", row -> row.droppedEvents() == null ? "Нет покрытия" : row.droppedEvents(), 105);
            instances.column("runId", "value.runId", "Запуск JVM", row -> row.value().runId(), 310);
            instances.build();
            instances.getGrid().getColumnByKey("runId").setVisible(false);
            if (oldSessions != null) { master.remove(oldSessions); sessions.restore(oldSessions); }
            if (oldInstances != null) { master.remove(oldInstances); instances.restore(oldInstances); }
            master.add(sessions, instances); master.setFlexGrow(1, sessions, instances);
            if (sessionPosition.key != null && sessionRows.stream().noneMatch(row -> sessionPosition.key.equals(row.value().sessionKey()))) clearSelection(sessionPosition, true);
            if (instancePosition.key != null && instanceRows.stream().noneMatch(row -> instancePosition.key.equals(row.value().runId()))) clearSelection(instancePosition, true);
            sessions.getGrid().addSelectionListener(event -> {
                if (event.getSource() != sessions.getGrid() || rebuilding || restoringSelection || sessions.filterChanging) return;
                if (!isAdmin()) { deny(); return; }
                var key = event.getFirstSelectedItem().map(row -> row.value().sessionKey()).orElse(null);
                sessionPosition.key = visible(sessions, key) == null ? null : key;
                sessionPosition.cleared = false; synchronizeSelection();
            });
            instances.getGrid().addSelectionListener(event -> {
                if (event.getSource() != instances.getGrid() || rebuilding || restoringSelection || instances.filterChanging) return;
                if (!isAdmin()) { deny(); return; }
                var key = event.getFirstSelectedItem().map(row -> row.value().runId()).orElse(null);
                instancePosition.key = visible(instances, key) == null ? null : key;
                instancePosition.cleared = false; synchronizeSelection();
            });
            sessionsTab.setLabel("Сеансы (" + sessionRows.size() + ")");
            instancesTab.setLabel("Экземпляры JVM (" + instanceRows.size() + ")");
        } finally { rebuilding = false; }
        showList();
    }

    private void showList() {
        showingSessions = lists.getSelectedTab() == sessionsTab;
        sessions.setVisible(lists.getSelectedTab() == sessionsTab);
        instances.setVisible(lists.getSelectedTab() == instancesTab);
        updateCount();
        synchronizeSelection();
    }

    private void filtersChanged() {
        if (rebuilding) return;
        if (!isAdmin()) { deny(); return; }
        updateCount(); synchronizeSelection();
    }

    private static <T> T visible(FlatGrid<T> grid, UUID key) {
        if (key == null) return null;
        return grid.getGrid().getDataProvider().fetch(new Query<>()).filter(row -> key.equals(grid.key.apply(row))).findFirst().orElse(null);
    }

    private void synchronizeSelection() {
        if (rebuilding || sessions == null || instances == null) return;
        var session = visible(sessions, sessionPosition.key); var instance = visible(instances, instancePosition.key);
        restoringSelection = true;
        try {
            if (session == null) sessions.getGrid().deselectAll(); else sessions.getGrid().select(session);
            if (instance == null) instances.getGrid().deselectAll(); else instances.getGrid().select(instance);
        } finally { restoringSelection = false; }
        if (session == null) sessionPosition.expanded = false;
        if (instance == null) instancePosition.expanded = false;
        var position = position();
        var selected = showingSessions ? session : instance;
        if (selected == null) {
            if (tracePanel != null) tracePanel.suspend();
            if (terminationPanel != null) terminationPanel.suspend();
            details.clear();
            selectedTitle.setText(showingSessions ? "Выберите сеанс" : "Выберите экземпляр JVM"); selectedIdentity.setText("");
            selectedStatus.setText(position.key != null ? "Выбранная строка скрыта фильтром."
                    : position.cleared ? "Выбор сброшен: адресат отсутствовал в обновлённом снимке." : "");
        } else {
            selectedTitle.setText(showingSessions ? "Сеанс · " + session.value().userId() : "Экземпляр · " + instance.value().instanceId());
            selectedIdentity.setText(position.key.toString());
            selectedStatus.setText(snapshotCurrent && scopeMatches() ? "" : "Показаны сохранённые сведения; действия недоступны.");
            boolean enabled = targetKey() != null;
            if (showingSessions) {
                long generation = snapshotGeneration;
                if (tracePanel != null) tracePanel.show(session.value(), PresenceTraceState.resolve(session.value(), session.owner(), snapshot.readAt(),
                        staleAfter, requestedWindows, traceSettingsAvailable), snapshot.readAt(), snapshotGeneration, enabled);
                if (!showingSessions || generation != snapshotGeneration || !session.value().sessionKey().equals(sessionPosition.key)
                        || visible(sessions, sessionPosition.key) == null || enabled != (targetKey() != null)) return;
                if (terminationPanel != null) terminationPanel.show(session.value(), session.owner(), enabled);
                details.session(session.value(), session.owner(), snapshot.readAt(), enabled, journalNavigation != null, tracePanel, terminationPanel);
            } else {
                if (tracePanel != null) tracePanel.suspend();
                if (terminationPanel != null) terminationPanel.suspend();
                details.instance(instance.value(), snapshot.readAt(), enabled, journalNavigation != null);
            }
        }
        copyKey.setEnabled(targetKey() != null); expand.setEnabled(selected != null);
        applyLayout();
    }

    private ListPosition position() { return showingSessions ? sessionPosition : instancePosition; }
    private void saveDivider() {
        var value = split.getSplitterPosition();
        if (!position().expanded && value != null && Double.isFinite(value)) position().divider = value;
    }
    private void applyLayout() {
        boolean expanded = position().expanded;
        master.setVisible(!expanded); split.setSplitterPosition(expanded ? 0 : position().divider);
        expand.setText(expanded ? "Вернуться к списку" : "Развернуть");
    }
    private void toggleExpanded() {
        if (!isAdmin()) { deny(); return; }
        if (!expand.isEnabled()) return;
        saveDivider(); position().expanded = !position().expanded; applyLayout();
    }
    private static void clearSelection(ListPosition position, boolean removed) {
        position.key = null; position.expanded = false; position.cleared = removed;
    }

    RegistryReader.Session sessionTarget() {
        if (!showingSessions || !snapshotCurrent || !scopeMatches() || !isAdmin()) return null;
        var row = visible(sessions, sessionPosition.key); return row == null ? null : row.value();
    }
    RegistryReader.Instance instanceTarget() {
        if (showingSessions || !snapshotCurrent || !scopeMatches() || !isAdmin()) return null;
        var row = visible(instances, instancePosition.key); return row == null ? null : row.value();
    }
    private UUID targetKey() {
        if (showingSessions) { var target = sessionTarget(); return target == null ? null : target.sessionKey(); }
        var target = instanceTarget(); return target == null ? null : target.runId();
    }
    private void copySelectedKey() {
        var key = targetKey(); if (key != null) TelemetryUi.copyText(key.toString());
    }

    void onJournal(java.util.function.Consumer<OperationJournal.Scope> navigation) { journalNavigation = navigation; synchronizeSelection(); }
    void onSessionTraces(java.util.function.Consumer<SessionTraceTarget> navigation) {
        traceListNavigation=navigation;
        if (tracePanel != null) tracePanel.onSessionTraces(this::openSessionTraces);
    }
    private void openSessionTraces(UUID key) {
        var selected=sessionTarget(); if (selected == null || !selected.sessionKey().equals(key) || traceListNavigation == null) return;
        var owner=snapshot.instances().stream().filter(value -> value.runId().equals(selected.runId())).findFirst().orElseThrow();
        traceListNavigation.accept(new SessionTraceTarget(key,selected.runId(),selected.userId(),owner.computer(),selected.loginAt()));
    }
    void configureTrace(TraceService service, OperationJournal journal, java.util.function.Consumer<PresenceTracePanel.Target> navigation) {
        if (service == null || !service.addressedTracingEnabled() || journal == null) return;
        traceService = service;
        tracePanel = new PresenceTracePanel(journal, target -> {
            var selected = sessionTarget();
            if (selected == null || !selected.sessionKey().equals(target.sessionKey())) return;
            var owner = snapshot.instances().stream().filter(value -> value.runId().equals(selected.runId())).findFirst().orElseThrow();
            var state = PresenceTraceState.resolve(selected, owner, snapshot.readAt(), staleAfter, requestedWindows, traceSettingsAvailable);
            if (target.windowId().equals(state.lookupWindow())) navigation.accept(target);
        });
        tracePanel.onManagement(this::manageTrace,this::canManageTrace);
        if (traceListNavigation != null) tracePanel.onSessionTraces(this::openSessionTraces);
    }
    private boolean canManageTrace() {
        var selected = sessionTarget();
        if (selected == null || !traceSettingsAvailable) return false;
        var scope = TraceService.Scope.session(selected.runId(), selected.sessionKey(), selected.userId());
        var window = requestedWindows.get(scope.key());
        return canStartTrace() || window != null && window.scope().equals(scope);
    }
    private boolean canStartTrace() {
        var selected=sessionTarget(); if (selected == null || !traceSettingsAvailable) return false;
        var owner=snapshot.instances().stream().filter(value -> value.runId().equals(selected.runId())).findFirst().orElseThrow();
        var published=PresenceDetails.ageMillis(selected.publishedAt(),snapshot.readAt());
        var heartbeat=PresenceDetails.ageMillis(owner.heartbeatAt(),snapshot.readAt());
        if (!"ACTIVE".equals(selected.state()) || !"UP".equals(owner.state()) || !owner.capabilities().contains("SESSION_TRACE")
                || published == null || heartbeat == null) return false;
        long elapsed = Math.max(0, System.nanoTime() - snapshotNanos) / 1_000_000;
        if (published > staleAfter.toMillis() - elapsed || heartbeat > staleAfter.toMillis() - elapsed) return false;
        return true;
    }
    private void manageTrace() {
        if (!canManageTrace()) return;
        var selected=sessionTarget(); long generation=snapshotGeneration;
        var live=snapshot.sessions().stream().filter(value -> "ACTIVE".equals(value.state())).toList();
        var dialog=new TraceCommandDialog(traceService,selected,requestedWindows,
                (int)live.stream().filter(value -> selected.userId().equals(value.userId())).count(),live.size(),
                () -> generation == snapshotGeneration && sessionTarget() != null
                        && selected.sessionKey().equals(sessionTarget().sessionKey()) && traceSettingsAvailable,
                this::canStartTrace,this::refresh);
        if (traceListNavigation != null) dialog.onSessionTraces(
                () -> sessionTarget() != null && selected.sessionKey().equals(sessionTarget().sessionKey()),
                () -> openSessionTraces(selected.sessionKey()));
        dialog.open();
    }
    void active(boolean value) { active = value; if (terminationPanel != null) terminationPanel.active(value); }
    void configureTermination(org.ipro.telemetry.api.SessionTerminationService service) {
        if (service == null || !service.enabled()) return;
        terminationService = service;
        terminationPanel = new SessionTerminationPanel(service, this::canManageTermination, this::refresh);
        terminationPanel.active(active); synchronizeSelection();
    }
    private boolean canManageTermination() {
        var selected = sessionTarget();
        if (selected == null || terminationService == null || !terminationService.enabled()) return false;
        var owner = snapshot.instances().stream().filter(value -> value.runId().equals(selected.runId())).findFirst().orElse(null);
        if (owner == null || owner.protocolVersion() != 1 || !owner.capabilities().contains("SESSION_TERMINATION")
                || !"UP".equals(owner.state()) || !"ACTIVE".equals(selected.state())) return false;
        Long published = PresenceDetails.ageMillis(selected.publishedAt(), snapshot.readAt());
        Long heartbeat = PresenceDetails.ageMillis(owner.heartbeatAt(), snapshot.readAt());
        long elapsed = Math.max(0, System.nanoTime() - snapshotNanos) / 1_000_000;
        return published != null && heartbeat != null && published <= staleAfter.toMillis() - elapsed && heartbeat <= staleAfter.toMillis() - elapsed;
    }
    void openJournal(UUID key, boolean session, boolean userOnly, String operationId) {
        if (journalNavigation == null) return;
        RegistryOperations saved; OperationJournal.Scope scope;
        if (session) {
            var value = sessionTarget(); if (value == null || !value.sessionKey().equals(key)) return;
            var owner = visible(sessions, key).owner();
            saved = RegistryOperations.read(value.operationDetails());
            scope = userOnly ? new OperationJournal.Scope(value.userId(), null, null, null, null)
                    : new OperationJournal.Scope(value.userId(), key.toString(), owner.instanceId(), owner.runId().toString(), operationId);
        } else {
            var value = instanceTarget(); if (value == null || !value.runId().equals(key) || userOnly) return;
            saved = RegistryOperations.read(value.operationDetails());
            scope = new OperationJournal.Scope(null, null, value.instanceId(), value.runId().toString(), operationId);
        }
        if (operationId != null && saved.running().stream().noneMatch(op -> operationId.equals(op.operationId()))
                && (saved.lastCompleted() == null || !operationId.equals(saved.lastCompleted().operation().operationId()))) return;
        journalNavigation.accept(scope);
    }
    private void showOwner(UUID sessionKey) {
        var value = sessionTarget(); if (value == null || !value.sessionKey().equals(sessionKey)) return;
        var owner = snapshot.instances().stream().filter(row -> row.runId().equals(value.runId())).findFirst().orElse(null);
        if (owner == null) return;
        // A visible explicit transition must not silently erase the JVM list's filters.
        if (visible(instances, owner.runId()) == null) {
            notice.setText("JVM-владелец скрыта фильтрами списка экземпляров. Снимите их, чтобы перейти."); return;
        }
        notice.setText("");
        instancePosition.key = owner.runId(); instancePosition.cleared = false; lists.setSelectedTab(instancesTab);
        synchronizeSelection();
    }

    private RegistryReader.Request requestedScope() {
        if (mode.getValue() == RegistryReader.Mode.CURRENT) return RegistryReader.Request.current();
        if (mode.getValue() == null || from.isInvalid() || to.isInvalid() || from.getValue() == null || to.getValue() == null || to.getValue().isBefore(from.getValue()))
            throw new IllegalArgumentException("Invalid registry period");
        return RegistryReader.Request.retained(from.getValue().atStartOfDay(TelemetryUi.ZONE).toInstant(),
                to.getValue().plusDays(1).atStartOfDay(TelemetryUi.ZONE).toInstant());
    }
    private boolean scopeMatches() {
        try { return snapshot != null && snapshot.request().equals(requestedScope()); }
        catch (RuntimeException invalid) { return false; }
    }
    private void scopeChanged() {
        pendingScope.setText(snapshot != null && !scopeMatches() ? "Условия изменены. Нажмите «Обновить», чтобы применить их." : "");
        synchronizeSelection();
    }
    private static String scopeLabel(RegistryReader.Request request) {
        return request.mode() == RegistryReader.Mode.CURRENT ? "текущие" : "период: "
                + request.from().atZone(TelemetryUi.ZONE).toLocalDate() + " — "
                + request.to().minusNanos(1).atZone(TelemetryUi.ZONE).toLocalDate() + " (МСК)";
    }
    private static DatePicker date(String label) {
        var picker = new DatePicker(label); picker.setWidth("190px"); picker.setLocale(java.util.Locale.forLanguageTag("ru-RU"));
        picker.setI18n(new DatePicker.DatePickerI18n().setDateFormat("dd.MM.yyyy").setFirstDayOfWeek(1)
                .setMonthNames(List.of("Январь", "Февраль", "Март", "Апрель", "Май", "Июнь", "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь"))
                .setWeekdays(List.of("Воскресенье", "Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота"))
                .setWeekdaysShort(List.of("Вс", "Пн", "Вт", "Ср", "Чт", "Пт", "Сб")).setToday("Сегодня").setCancel("Отмена"));
        return picker;
    }

    private void updateCount() {
        if (sessions == null || instances == null) return;
        if (lists.getSelectedTab() == sessionsTab) {
            long users = sessions.getGrid().getDataProvider().fetch(new Query<>())
                    .map(row -> row.value().userId()).distinct().count();
            shown.setText("Показано сеансов: " + sessions.getGrid().getDataProvider().size(new Query<>())
                    + " из " + (snapshot == null ? 0 : snapshot.sessions().size()) + " · пользователей: " + users);
            shown.setVisible(snapshot != null && sessions.getGrid().getDataProvider().size(new Query<>()) != snapshot.sessions().size());
        } else {
            shown.setText("Показано экземпляров JVM: " + instances.getGrid().getDataProvider().size(new Query<>())
                    + " из " + (snapshot == null ? 0 : snapshot.instances().size()));
            shown.setVisible(snapshot != null && instances.getGrid().getDataProvider().size(new Query<>()) != snapshot.instances().size());
        }
    }

    private void failed(String message) {
        if (maintenance != null) maintenance.snapshot(null);
        snapshotCurrent = false; synchronizeSelection();
        notice.setText(message + (snapshot == null ? " Снимок не загружен." : " Показан предыдущий снимок."));
    }

    private void clear(String message) {
        if (maintenance != null) { maintenance.snapshot(null); if (!isAdmin()) maintenance.refresh(); }
        snapshot = null; snapshotCurrent = false; clearSelection(sessionPosition, false); clearSelection(instancePosition, false);
        readTime.setText(""); totals.setText(""); pendingScope.setText("");
        replaceRows(List.of(), List.of()); notice.setText(message);
    }

    private void deny() { clear("Доступно только администратору."); }

    DiagnosticsState.Period journalPeriod(java.time.Clock clock) {
        if (snapshot != null && snapshot.request().mode() == RegistryReader.Mode.RETAINED) {
            var request = snapshot.request();
            return new DiagnosticsState.Period(DiagnosticsState.Preset.CUSTOM, request.from(), request.to(), clock.instant());
        }
        return DiagnosticsState.Period.capture(DiagnosticsState.Preset.DAYS7, null, null, clock);
    }

    static boolean isAdmin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)
                && !"anonymousUser".equals(auth.getPrincipal())
                && auth.getAuthorities().stream().anyMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()));
    }

    private static String time(java.time.Instant value) { return value == null ? "—" : TelemetryUi.formatTime(value); }
    private static String sessionState(String state) {
        return switch (state) { case "ACTIVE" -> "Открыт"; case "CLOSING" -> "Закрывается";
            case "ENDED" -> "Завершён"; case "REVOKED" -> "Отозван"; default -> state; };
    }
    private static String instanceState(String state) {
        return switch (state) { case "UP" -> "Без отметки остановки"; case "STOPPED" -> "Остановлен"; default -> state; };
    }

    private static final class FlatGrid<T> extends InMemoryFilterGrid<T> {
        private final Runnable changed;
        private final Function<T, UUID> key;
        private boolean filterChanging;
        private final Map<String, TextFilter<T>> filters = new LinkedHashMap<>();
        FlatGrid(Class<T> type, List<T> rows, Function<T, UUID> key, Runnable changed) {
            super(type, rows); this.changed = changed; this.key = key;
            replaceDataProvider(new DataProviderWrapper<T, Void, Void>(getDataProvider()) {
                @Override protected Void getFilter(Query<T, Void> query) { return null; }
                @Override public Object getId(T item) { return key.apply(item); }
            });
            setSizeFull(); addClassName("tl-presence-grid"); setCompact(true); setVisualFilterButtonVisible(false); setConditionalFormatButtonVisible(false);
            getGrid().setPageSize(50); getGrid().setMultiSort(true); getGrid().setSelectionMode(com.vaadin.flow.component.grid.Grid.SelectionMode.SINGLE);
        }
        void column(String key, String path, String caption, ValueProvider<T, ?> display, int width) {
            column(key, path, path, caption, display, width);
        }
        void column(String key, String sortPath, String filterPath, String caption, ValueProvider<T, ?> display, int width) {
            addColumn(key, sortPath, caption, false, display).setAutoWidth(false).setResizable(true).setWidth(width + "px").setFlexGrow(0);
            var filter = new TextFilter<T>();
            filter.getTextField().setWidthFull(); filter.getTextField().setMinWidth("0");
            filters.put(key, filter); addFilter(key, filterPath, filter);
        }
        void restore(FlatGrid<T> old) {
            var saved = new LinkedHashMap<String, FilterValue>();
            old.filters.forEach((key, filter) -> saved.put(key, new FilterValue(filter.getModeSelect().getValue(), filter.getTextField().getValue())));
            saved.forEach((key, value) -> {
                var filter = filters.get(key);
                if (filter != null) { filter.getModeSelect().setValue(value.mode()); filter.getTextField().setValue(value.text()); }
            });
            var sort = old.getGrid().getSortOrder().stream().map(order -> new SortValue(order.getSorted().getKey(), order.getDirection())).toList();
            getGrid().sort(sort.stream().map(order -> new GridSortOrder<>(getGrid().getColumnByKey(order.key()), order.direction())).toList());
        }
        @Override protected void onFilterChanged() {
            filterChanging = true;
            try { super.onFilterChanged(); } finally { filterChanging = false; }
            if (changed != null) changed.run();
        }
    }

    InMemoryFilterGrid<SessionRow> sessionGrid() { return sessions; }
    InMemoryFilterGrid<InstanceRow> instanceGrid() { return instances; }
    TextFilter<SessionRow> sessionFilter(String key) { return sessions.filters.get(key); }
    TextFilter<InstanceRow> instanceFilter(String key) { return instances.filters.get(key); }
    Tabs listTabs() { return lists; }
    String countText() { return shown.getText(); }
    String totalText() { return totals.getText(); }
    String noticeText() { return notice.getText(); }
    SplitLayout split() { return split; }
    Button copyKeyButton() { return copyKey; }
    Button expandButton() { return expand; }
    ComboBox<RegistryReader.Mode> mode() { return mode; }
    DatePicker from() { return from; }
    DatePicker to() { return to; }
    String selectionText() { return selectedTitle.getText() + " " + selectedIdentity.getText() + " " + selectedStatus.getText(); }
    PresenceDetails details() { return details; }
}
