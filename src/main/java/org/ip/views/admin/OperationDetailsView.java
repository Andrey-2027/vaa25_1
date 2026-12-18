package org.ip.views.admin;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.textfield.TextArea;
import org.ipro.form.DialogForm;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.OperationTimeline;
import org.ipro.telemetry.api.AccessDenial;
import org.springframework.data.domain.PageRequest;

/** One persisted snapshot, one tree instance, and independently paged related evidence. */
final class OperationDetailsView extends DialogForm<Void> {
    private static final int EVENT_PAGE_SIZE = 50;
    private final OperationJournal journal;
    private final OperationJournal.Details snapshot;
    private final String payload;
    private final OperationDetails parsed;
    private final PayloadTreeView treeView;
    private final OperationQueriesView queriesView;
    private final int n1Threshold;
    private TraceActions.Context traceContext;
    private Details explanationDetails, traceDetails;
    private final Tabs tabs = new Tabs();
    private final VerticalLayout pages = area();
    private final Map<Tab, Component> tabPages = new LinkedHashMap<>();
    private final Grid<OperationJournal.Event> events = new Grid<>();
    private final TextArea eventText = text("Подробности связанного события", "");
    private final Span eventStatus = new Span();
    private final Span availability = new Span();
    private final Button previous = new Button("Назад"), next = new Button("Далее");
    private final Button openEvent = new Button("Открыть событие");
    private int eventPage;

    static Optional<OperationDetailsView> openOperation(OperationJournal journal, OperationJournal.Row selected) {
        return openOperation(journal, selected, 0);
    }
    static Optional<OperationDetailsView> openSaved(OperationJournal journal,OperationJournal.Details details,int n1Threshold,TraceActions.Context context){
        return show(Optional.of(details),journal,details.operation().primaryEventId(),details.operation().matchedEventId(),n1Threshold,context);
    }
    static Optional<OperationDetailsView> openOperation(OperationJournal journal, OperationJournal.Row selected, int n1Threshold) {
        return show(journal.details(selected.key(), PageRequest.of(0, EVENT_PAGE_SIZE)), journal,
                selected.primaryEventId(), selected.matchedEventId(), n1Threshold);
    }
    static Optional<OperationDetailsView> openOperation(OperationJournal journal, OperationJournal.Row selected, int n1Threshold, TraceActions.Context context) {
        return show(journal.details(selected.key(), PageRequest.of(0, EVENT_PAGE_SIZE)),journal,selected.primaryEventId(),selected.matchedEventId(),n1Threshold,context);
    }

    static Optional<OperationDetailsView> openEvent(OperationJournal journal, long eventId) {
        return openEvent(journal, eventId, 0);
    }
    static Optional<OperationDetailsView> openTrace(OperationJournal journal, java.util.UUID session, java.util.UUID window,
                                                   long eventId, int n1Threshold, TraceActions.Context context) {
        return show(journal.traceDetails(session, window, eventId, PageRequest.of(0, EVENT_PAGE_SIZE)),
                journal, eventId, eventId, n1Threshold, context);
    }
    static Optional<OperationDetailsView> openEvent(OperationJournal journal, long eventId, int n1Threshold) {
        return show(journal.detailsForEvent(eventId, PageRequest.of(0, EVENT_PAGE_SIZE)), journal, eventId, eventId, n1Threshold);
    }
    static Optional<OperationDetailsView> openEvent(OperationJournal journal, long eventId, int n1Threshold, TraceActions.Context context) {
        return show(journal.detailsForEvent(eventId, PageRequest.of(0, EVENT_PAGE_SIZE)),journal,eventId,eventId,n1Threshold,context);
    }

    private static Optional<OperationDetailsView> show(Optional<OperationJournal.Details> result,
                                                       OperationJournal journal, long entryId, long matchedId, int n1Threshold) {
        return show(result,journal,entryId,matchedId,n1Threshold,null);
    }
    private static Optional<OperationDetailsView> show(Optional<OperationJournal.Details> result,
                                                       OperationJournal journal, long entryId, long matchedId, int n1Threshold, TraceActions.Context context) {
        if (result.isEmpty()) {
            Notification.show("Операция больше недоступна. Обновите список.");
            return Optional.empty();
        }
        var details = result.get();
        var view = new OperationDetailsView(details, journal, details.payload(), details.payloadEventId(), entryId, matchedId, n1Threshold);
        if(context!=null)view.attachTraceActions(context,details.payloadEventId());
        view.open();
        return Optional.of(view);
    }

    OperationDetailsView(OperationJournal.Details snapshot, OperationJournal journal, long entryId, long matchedId) {
        this(snapshot, journal, snapshot.payload(), snapshot.payloadEventId(), entryId, matchedId, 0);
    }

    /** Compatibility for callers that already have a saved payload but no operation service. */
    OperationDetailsView(String payload, long eventId) {
        this(null, null, payload, eventId, eventId, eventId, 0);
    }

    private OperationDetailsView(OperationJournal.Details snapshot, OperationJournal journal, String source,
                                 Long sourceId, long entryId, long matchedId, int n1Threshold) {
        super("Подробности операции · №" + (snapshot == null ? entryId : snapshot.operation().primaryEventId()));
        this.snapshot = snapshot;
        this.journal = journal;
        this.n1Threshold = n1Threshold;
        payload = source == null ? "" : source;
        parsed = OperationDetailsReader.read(source);
        var timeline = OperationTimeline.from(parsed);
        treeView = payload.isBlank() ? null : PayloadTreeView.build(payload, parsed, timeline);
        queriesView = new OperationQueriesView(parsed, timeline, owner -> {
            if (treeView != null && treeView.selectOwner(owner)) tabs.setSelectedIndex(0);
        });
        withoutOk(); setEnterIsOk(false);
        setWidth("1200px"); setHeight("min(760px, calc(100dvh - 24px))");
        setMaxWidth("calc(100vw - 24px)"); setMaxHeight("calc(100dvh - 24px)");
        addClassNames("tl-operation-dialog", "tl-operation-card");
        getBody().setSizeFull();
        getBody().getStyle().set("overflow", "hidden").set("min-width", "0");
        add(summary(), identifiers(sourceId, entryId, matchedId));
        availability.getElement().setAttribute("role", "status");
        availability.addClassName("tl-payload-legend");
        availability.getStyle().set("max-height", "5em").set("overflow", "auto")
                .set("overflow-wrap", "anywhere").set("flex-shrink", "0");
        availability.setText(payload.isBlank()
                ? "Подробный замер не сохранён или срок его хранения истёк. Доступные сведения операции показаны отдельно."
                : "Источник подробностей: событие №" + sourceId + ". Дерево и JSON показывают один сохранённый payload.");
        if (!payload.isBlank()) {
            String limits = parsed.limitations().stream().map(DiagnosticsNames::limitation).distinct()
                    .collect(java.util.stream.Collectors.joining(" "));
            if (!limits.isBlank()) availability.setText(availability.getText() + " " + limits);
            if (!parsed.complete() || (parsed.sqlCapture() != null && parsed.sqlCapture().partial())) {
                availability.addClassName("tl-payload-notice");
            }
        }
        add(availability, explanation(timeline));
        addTab("Ход выполнения", treeView == null ? new Span("Нет сохранённого дерева выполнения.") : treeView);
        addTab("Запросы", queriesView);
        addTab("Запись", recordPage());
        addTab("Связанные", relatedPage());
        addTab("JSON", textPage("Исходный JSON", payload));
        tabs.setWidthFull(); tabs.getStyle().set("flex-shrink", "0");
        tabs.addSelectedChangeListener(e -> tabPages.forEach((tab, page) -> page.setVisible(tab == e.getSelectedTab())));
        add(tabs, pages); getBody().setFlexGrow(1, pages);
        tabs.setSelectedIndex(0);
        tabPages.forEach((tab, page) -> page.setVisible(tab == tabs.getSelectedTab()));
        if (snapshot != null) showEvents(snapshot.events());
        else {
            eventStatus.setText("Связанные события недоступны из этого просмотра.");
            previous.setEnabled(false); next.setEnabled(false);
        }
    }

    private Component summary() {
        var row = snapshot == null ? null : snapshot.operation();
        String name = row == null ? parsed.root().name() : row.operation();
        String actor = row == null ? parsed.user() : row.user();
        var at = row == null ? parsed.startedAt() : row.startedAt();
        String outcome = row == null ? (parsed.errorMessage() == null ? "Исход не сохранён" : "Ошибка")
                : JournalPanel.outcomeName(row.outcome());
        var result = area(); result.setSizeUndefined(); result.setWidthFull();
        result.getStyle().set("flex-shrink", "0");
        var action = new Span(DiagnosticsNames.operation(name));
        action.setTitle("Техническое имя: " + known(name));
        action.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
        var context = new Span(outcome + " · " + known(actor) + " · "
                + (at == null ? "Время не сохранено" : TelemetryUi.formatTime(at) + " МСК"));
        String entity = row == null ? parsed.root().context().get("entity") : row.entity();
        String entityId = row == null ? parsed.root().context().get("entityId") : row.entityId();
        var record = new Span("Объект / запись: " + known(DiagnosticsNames.entity(entity))
                + (entityId == null ? "" : " #" + entityId));
        var duration = row == null ? parsed.root().durationMs() : row.durationMs();
        var sqlCount = row == null ? parsed.root().sql().count() : row.sqlCount();
        var sqlMs = row == null ? parsed.root().sql().totalMs() : row.sqlTotalMs();
        var metrics = new Span("Всего: " + PayloadTreeView.number(duration) + " мс · SQL: "
                + PayloadTreeView.number(sqlCount) + " · " + PayloadTreeView.number(sqlMs) + " мс");
        var line = new HorizontalLayout(context, record, metrics);
        line.setWrap(true); line.setWidthFull();
        result.add(action, line); return result;
    }

    private Component identifiers(Long sourceId, long entryId, long matchedId) {
        var row = snapshot == null ? null : snapshot.operation();
        String operationId = row == null ? parsed.operationId() : row.key().operationId();
        String traceId = row == null ? parsed.traceId() : row.traceId();
        String instance = row == null ? parsed.origin().instanceId() : row.key().instanceId();
        String run = row == null ? parsed.origin().runId() : row.key().runId();
        String build = row == null ? parsed.origin().build() : row.build();
        String value = "operationId: " + known(operationId) + "\nTrace ID: " + known(traceId)
                + "\ninstanceId: " + known(instance) + "\nrunId: " + known(run) + "\nСборка: " + known(build)
                + "\nОткрыто по событию: №" + entryId + "\nСовпадение фильтров: №" + matchedId
                + "\nОсновное событие: " + (row == null ? "Не установлено" : "№" + row.primaryEventId())
                + "\nИсточник payload: " + (sourceId == null ? "Не сохранён" : "№" + sourceId);
        var content = area(); content.setSizeUndefined(); content.setWidthFull();
        content.add(new Span(value)); content.getChildren().forEach(c -> c.getElement().getStyle().set("white-space", "pre-wrap").set("overflow-wrap", "anywhere"));
        var actions = new HorizontalLayout(copy("Копировать operationId", operationId), copy("Копировать Trace ID", traceId),
                copy("Копировать идентификаторы", value));
        actions.setWrap(true); content.add(actions);
        var details = new Details("Идентификаторы и источник", content);
        details.setWidthFull(); details.getStyle().set("max-height", "35vh").set("overflow", "auto").set("flex-shrink", "0");
        return details;
    }

    private Component recordPage() {
        var value = new StringBuilder();
        var nodes = new ArrayDeque<OperationDetails.Node>(); nodes.add(parsed.root());
        while (!nodes.isEmpty()) {
            var node = nodes.removeFirst();
            if (!node.context().isEmpty() || node.entityData() != null) {
                value.append(DiagnosticsNames.operation(node.name())).append("\nТехническое имя: ").append(node.name()).append('\n');
                node.context().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                        value.append(DiagnosticsNames.contextLabel(entry.getKey())).append(" [").append(entry.getKey())
                                .append("]: ").append(entry.getValue()).append('\n'));
                if (node.entityData() != null) value.append("Снимок на момент операции:\n").append(node.entityData()).append('\n');
                value.append('\n');
            }
            nodes.addAll(node.children());
        }
        if (!value.isEmpty()) value.append("Снимки показывают только сохранённые сведения; значения могли быть маскированы или сокращены. Маски не раскрываются. Текущее состояние записи из БД не подставляется.");
        return textPage("Сохранённый контекст и снимки записей", value.isEmpty()
                ? "Контекст и снимок записи не сохранены. Текущее состояние записи из БД не подставляется." : value.toString());
    }

    private Component explanation(OperationTimeline timeline) {
        var findings = OperationVerdict.evaluate(parsed, timeline, OperationDetailsReader.readError(payload), AccessDenial.read(payload),
                snapshot == null ? null : snapshot.operation().outcome(), n1Threshold);
        var content = text("Наблюдения, возможные причины и проверки", OperationVerdict.render(findings));
        content.setHeight("220px");
        var reading = new VerticalLayout(new Span("Сверните «Пояснения операции», чтобы вернуться к дереву и вкладкам."), content);
        reading.setPadding(false);reading.setSpacing(false);
        var details = new Details("Пояснения операции", reading); details.setWidthFull();
        details.getStyle().set("flex-shrink", "0").set("max-height", "55vh").set("overflow", "auto");
        explanationDetails=details;
        details.addOpenedChangeListener(e -> readingMode(details,e.isOpened()));
        return details;
    }

    void attachTraceActions(TraceActions.Context context,Long sourceId) {
        traceContext=context;
        var actions=new TraceActions(context,snapshot==null?parsed.user():snapshot.operation().user(),sourceId,payload);
        traceDetails=new Details("Действия TRACE",actions);traceDetails.setWidthFull();traceDetails.setVisible(false);
        traceDetails.getStyle().set("min-height","0").set("overflow","auto").set("flex-shrink","1");
        getBody().setFlexGrow(1,traceDetails);
        var trigger=new Button("Трассировка и файлы",e->traceDetails.setOpened(!traceDetails.isOpened()));
        getFooterStart().add(trigger);
        traceDetails.addOpenedChangeListener(e->{
            traceDetails.setVisible(e.isOpened());trigger.setText(e.isOpened()?"Вернуться к операции":"Трассировка и файлы");
            readingMode(traceDetails,e.isOpened());
        });
        getBody().addComponentAtIndex(getBody().getChildren().toList().indexOf(tabs),traceDetails);
    }
    private void readingMode(Details current,boolean open) {
        var other=current==explanationDetails?traceDetails:explanationDetails;
        if(open&&other!=null)other.setOpened(false);
        boolean expanded=open||other!=null&&other.isOpened();
        tabs.setVisible(!expanded);pages.setVisible(!expanded);
    }

    private Component relatedPage() {
        events.addColumn(OperationJournal.Event::id).setHeader("ID").setWidth("80px").setFlexGrow(0);
        events.addColumn(e -> TelemetryUi.formatTime(e.startedAt())).setHeader("Время (МСК)").setWidth("200px").setFlexGrow(0);
        events.addColumn(e -> DiagnosticsNames.category(e.category())).setHeader("Категория");
        events.addColumn(e -> DiagnosticsNames.operation(e.operation())).setHeader("Действие");
        events.setSizeFull(); events.addThemeVariants(GridVariant.LUMO_COMPACT);
        events.asSingleSelect().addValueChangeListener(e -> {
            var event = e.getValue(); openEvent.setEnabled(event != null && journal != null);
            eventText.setValue(event == null ? "Выберите связанное событие."
                    : "Событие №" + event.id() + " · " + DiagnosticsNames.level(event.level())
                    + "\nПользователь: " + known(event.user()) + "\nTrace ID: " + known(event.traceId())
                    + "\nКод диагностики: " + known(event.diagnosticCode()) + "\nСлучай ошибки: " + known(event.occurrenceId())
                    + "\n\n" + (event.errorMessage() == null ? "Сообщение об ошибке отсутствует." : event.errorMessage()));
        });
        openEvent.setEnabled(false);
        openEvent.addClickListener(e -> events.asSingleSelect().getOptionalValue().ifPresent(event -> openEvent(journal, event.id(), n1Threshold, traceContext)));
        previous.addClickListener(e -> loadEvents(eventPage - 1)); next.addClickListener(e -> loadEvents(eventPage + 1));
        var list = area(); list.add(new HorizontalLayout(previous, next, eventStatus), events); list.setFlexGrow(1, events);
        var inspector = area(); inspector.add(new HorizontalLayout(openEvent, copy("Копировать событие", eventText::getValue)), eventText);
        inspector.setFlexGrow(1, eventText);
        var split = new SplitLayout(list, inspector); split.setSizeFull(); split.setSplitterPosition(60);
        split.getStyle().set("min-height", "0").set("min-width", "0"); return split;
    }

    private void loadEvents(int page) {
        if (journal == null || snapshot == null || page < 0) return;
        var result = journal.details(snapshot.operation().key(), PageRequest.of(page, EVENT_PAGE_SIZE));
        if (result.isEmpty()) {
            events.deselectAll(); events.setItems(java.util.List.of()); previous.setEnabled(false); next.setEnabled(false);
            eventText.setValue("Связанные события больше недоступны.");
            eventStatus.setText("Операция больше недоступна.");
            availability.setText("Операция удалена из журнала. В окне остаётся ранее открытый снимок подробностей."); return;
        }
        var loaded = result.get().events();
        if (page > 0 && page >= loaded.getTotalPages()) {
            loadEvents(Math.max(0, loaded.getTotalPages() - 1)); return;
        }
        showEvents(loaded);
    }

    private void showEvents(org.springframework.data.domain.Page<OperationJournal.Event> loaded) {
        eventPage = loaded.getNumber(); events.deselectAll(); events.setItems(loaded.getContent());
        eventText.setValue("Выберите связанное событие.");
        eventStatus.setText("Страница " + (eventPage + 1) + " · Событий: " + loaded.getTotalElements());
        previous.setEnabled(loaded.hasPrevious()); next.setEnabled(loaded.hasNext());
    }

    private void addTab(String title, Component page) {
        var tab = new Tab(title); tabs.add(tab); tabPages.put(tab, page); pages.add(page);
    }
    private static VerticalLayout area() {
        var result = new VerticalLayout(); result.setSizeFull(); result.setPadding(false); result.setSpacing(false);
        result.getStyle().set("min-height", "0").set("min-width", "0").set("overflow", "hidden"); return result;
    }
    private static TextArea text(String title, String value) {
        var result = new TextArea(title); result.setReadOnly(true); result.setSizeFull(); result.setValue(value);
        result.getStyle().set("min-height", "0"); return result;
    }
    private static Component textPage(String title, String value) {
        var result = area(); var field = text(title, value);
        var copy = copy("Копировать текст", field::getValue); copy.setEnabled(!value.isBlank());
        result.add(copy, field); result.setFlexGrow(1, field); return result;
    }
    private static Button copy(String caption, String value) {
        var button = copy(caption, () -> value); button.setEnabled(value != null && !value.isBlank()); return button;
    }
    private static Button copy(String caption, java.util.function.Supplier<String> value) {
        return new Button(caption, e -> TelemetryUi.copyText(value.get()));
    }
    private static String known(String value) { return value == null || value.isBlank() ? "Не сохранено" : value; }

    PayloadTreeView payloadView() { return treeView; }
    OperationQueriesView queriesView() { return queriesView; }
    Tabs tabs() { return tabs; }
    Grid<OperationJournal.Event> events() { return events; }
}
