package org.ip.views.admin;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.Comparator;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dependency.CssImport;
import com.vaadin.flow.component.grid.ColumnTextAlign;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.OperationTimeline;
import org.ipro.telemetry.api.ServiceTimeline;

/** Reusable reader; time and SQL are calculated only by platform-telemetry. */
@CssImport("./styles/telemetry-grid.css")
public final class PayloadTreeView extends VerticalLayout {
    public record PayloadNode(String label, String detail, List<PayloadNode> children,
                              Double totalMs, Double selfMs, Integer sqlCount, Double sqlMs, boolean failed,
                              String itemId, ServiceTimeline.Interval interval, boolean sql, OperationDetails.Statement statement,
                              List<OperationTimeline.Range> segments) {
        public PayloadNode(String label, String detail, List<PayloadNode> children,
                           Double totalMs, Double selfMs, Integer sqlCount, Double sqlMs, boolean failed,
                           String itemId, ServiceTimeline.Interval interval, boolean sql, OperationDetails.Statement statement) {
            this(label, detail, children, totalMs, selfMs, sqlCount, sqlMs, failed, itemId, interval, sql, statement, List.of());
        }
        public PayloadNode(String label, String detail, List<PayloadNode> children,
                           Double totalMs, Double selfMs, Integer sqlCount, Double sqlMs, boolean failed,
                           String itemId, ServiceTimeline.Interval interval, boolean sql) {
            this(label, detail, children, totalMs, selfMs, sqlCount, sqlMs, failed, itemId, interval, sql, null);
        }
        public PayloadNode(String label, String detail, List<PayloadNode> children) {
            this(label, detail, children, null, null, null, null, false);
        }
        public PayloadNode(String label, String detail, List<PayloadNode> children,
                           Double totalMs, Double selfMs, Integer sqlCount, Double sqlMs, boolean failed) {
            this(label, detail, children, totalMs, selfMs, sqlCount, sqlMs, failed, UUID.randomUUID().toString());
        }
        public PayloadNode(String label, String detail, List<PayloadNode> children,
                           Double totalMs, Double selfMs, Integer sqlCount, Double sqlMs, boolean failed, String itemId) {
            this(label, detail, children, totalMs, selfMs, sqlCount, sqlMs, failed, itemId, null, false);
        }
        public PayloadNode {
            children = List.copyOf(children);
            segments = List.copyOf(segments);
            java.util.Objects.requireNonNull(itemId);
        }
        // Equal SQL samples are separate executions; hashing must not traverse the entire subtree.
        @Override public int hashCode() { return itemId.hashCode(); }
    }

    private final TreeGrid<PayloadNode> tree = new TreeGrid<>();
    private final TextArea detail = new TextArea("Подробности выбранного узла");
    private final Span sqlDuration = new Span();
    private final VerticalLayout master = new VerticalLayout();
    private final VerticalLayout inspector = new VerticalLayout();
    private final SplitLayout split = new SplitLayout(master, inspector);
    private final Button expand = new Button("Развернуть подробности");
    private final Button raw = new Button("Исходный JSON");
    private final Button sqlSummaryButton = new Button("Сводка SQL");
    private final Button treeMode = new Button("Дерево");
    private final Button waterfallMode = new Button("Водопад");
    private final ServiceTimeline timeline;
    private final Span timelineNotice = new Span();
    private final String payload;
    private final String sqlSummaryText;
    private final PayloadNode root;
    private final Map<OperationDetails.Node, PayloadNode> owners = new java.util.IdentityHashMap<>();
    private boolean expanded;
    private InspectorMode inspectorMode = InspectorMode.NODE;
    private boolean waterfall;
    private List<GridSortOrder<PayloadNode>> treeSort = List.of();
    private double divider = 60;

    private enum InspectorMode { NODE, RAW, SQL_SUMMARY }

    public static VerticalLayout build(String payloadJson) { return new PayloadTreeView(payloadJson); }
    static PayloadTreeView build(String payloadJson, OperationDetails parsed) {
        return new PayloadTreeView(payloadJson, parsed);
    }
    static PayloadTreeView build(String payloadJson, OperationDetails parsed, OperationTimeline timeline) {
        return new PayloadTreeView(payloadJson, parsed, timeline);
    }

    private PayloadTreeView(String payloadJson) {
        this(payloadJson, OperationDetailsReader.read(payloadJson));
    }

    private PayloadTreeView(String payloadJson, OperationDetails data) {
        this(payloadJson, data, OperationTimeline.from(data));
    }

    private PayloadTreeView(String payloadJson, OperationDetails data, OperationTimeline operation) {
        payload = payloadJson == null ? "" : payloadJson;
        var sqlSummary = data.sqlSummary();
        sqlSummaryText = sqlSummary == null ? null : describeSqlSummary(sqlSummary, data.root());
        timeline = operation.services();
        boolean legacy = data.schemaVersion() == 1;
        boolean failedRecord = data.schemaVersion() == 0 || data.errorMessage() != null || data.root().failed();
        AccessDenial denial = data.schemaVersion() == 0 ? AccessDenial.read(payloadJson) : null;
        ErrorDetails error = failedRecord ? OperationDetailsReader.readError(payloadJson) : null;
        var occurrence = failedRecord ? OperationDetailsReader.readOccurrence(payloadJson) : null;
        String errorText = error == null ? data.errorMessage() : describeError(error);
        if (occurrence != null) {
            errorText = "Случай ошибки: " + occurrence.occurrenceId() + (errorText == null ? "" : "\n\n" + errorText);
        }
        root = denial != null ? new PayloadNode("Отказ", describeDenial(denial), List.of())
                : data.schemaVersion() == 0 ? new PayloadNode(errorText == null ? "Данные события" : "Ошибка",
                errorText != null ? errorText : payload.isBlank() ? "Подробности не сохранены." : payload, List.of())
                : node(data.root(), timeline.root(), operation.root(), legacy, errorText, sqlSummary, owners);
        addClassName("tl-payload-view");
        setSizeFull(); setPadding(false); setSpacing(false);
        TextField traceId = new TextField("Trace ID");
        traceId.setReadOnly(true);
        String savedTraceId = data.traceId() == null && occurrence != null ? occurrence.traceId() : data.traceId();
        traceId.setValue(savedTraceId == null ? "" : savedTraceId);
        traceId.addClassName("tl-payload-trace");
        Button copyTrace = new Button("Копировать Trace ID", e -> TelemetryUi.copyText(traceId.getValue()));
        copyTrace.setEnabled(!traceId.isEmpty());
        HorizontalLayout tools = new HorizontalLayout(treeMode, waterfallMode, traceId, copyTrace, expand, raw);
        if (sqlSummary != null) {
            tools.addComponentAtIndex(4, sqlSummaryButton);
            sqlSummaryButton.addClickListener(e -> toggleInspector(InspectorMode.SQL_SUMMARY));
        }
        tools.setAlignItems(Alignment.END); tools.setWrap(true); tools.setWidthFull();
        tools.addClassName("tl-tree-toolbar");
        expand.addClickListener(e -> toggleExpanded());
        raw.addClickListener(e -> toggleInspector(InspectorMode.RAW));
        add(tools);
        if (data.schemaVersion() != 0) {
            Span sqlNotice = new Span("JDBC операции · " + (sqlSummary == null
                    ? coverageText(operation.coverage()) : summaryCoverage(sqlSummary)));
            boolean partial = sqlSummary == null ? operation.coverage().partial() : sqlSummary.partial();
            sqlNotice.addClassName(partial ? "tl-payload-notice" : "tl-payload-legend");
            sqlNotice.getElement().setAttribute("role", "status"); add(sqlNotice);
        }
        treeMode.addClickListener(e -> showWaterfall(false));
        waterfallMode.addClickListener(e -> showWaterfall(true));
        waterfallMode.setEnabled(timeline.available());
        waterfallMode.setTooltipText(timeline.available() ? "Сервисные вызовы и JDBC на общей временной шкале"
                : "В сохранённых данных нет достоверного интервала операции");
        if (denial == null && !data.limitations().isEmpty()) {
            Span notice = new Span(String.join(" ", data.limitations().stream()
                    .map(DiagnosticsNames::limitation).distinct().toList()));
            notice.addClassName("tl-payload-notice");
            notice.getElement().setAttribute("role", "status"); add(notice);
        }
        tree.addHierarchyColumn(PayloadNode::label).setHeader("Узел")
                .setKey("node").setWidth("190px").setFlexGrow(1).setResizable(true)
                .setTooltipGenerator(PayloadNode::label);
        tree.addComponentColumn(this::timelineCell).setKey("timeline").setHeader(timeAxis())
                .setWidth("260px").setFlexGrow(2).setResizable(true);
        metric("total", "Всего, мс", row -> number(row.totalMs()));
        metric("self", "Своё, мс", row -> number(row.selfMs()));
        metric("sqlCount", legacy ? "SQL свои" : "SQL", row -> number(row.sqlCount()));
        metric("sqlTime", legacy ? "SQL свои, мс" : "SQL, мс", row -> number(row.sqlMs()));
        if (legacy) {
            tree.getColumnByKey("sqlCount").setWidth("104px");
            tree.getColumnByKey("sqlTime").setWidth("118px");
        }
        tree.addThemeVariants(GridVariant.LUMO_COMPACT);
        tree.setSizeFull(); tree.addClassName("tl-payload-tree");
        tree.setPartNameGenerator(row -> row.failed() ? "tl-row-error" : null);
        tree.setItems(List.of(root), PayloadNode::children);
        tree.asSingleSelect().addValueChangeListener(e -> showSelectedNode());
        installRowNavigation();
        master.setSizeFull(); master.setPadding(false); master.setSpacing(false); master.add(tree);
        detail.setReadOnly(true); detail.setSizeFull(); detail.addClassName("tl-payload-text");
        Button copyDetail = new Button("Копировать текст", e -> TelemetryUi.copyText(detail.getValue()));
        inspector.setSizeFull(); inspector.setPadding(false); inspector.setSpacing(false);
        inspector.add(copyDetail, sqlDuration, detail); inspector.setFlexGrow(1, detail);
        split.setSizeFull(); split.setSplitterPosition(timeline.available() ? 68 : divider); split.addClassName("tl-payload-split");
        add(split); setFlexGrow(1, split);
        timelineNotice.addClassName("tl-payload-timeline-notice");
        timelineNotice.getElement().setAttribute("role", "status"); add(timelineNotice);
        Span legend = new Span("Своё включает собственный JDBC и исключает дочерние вызовы. Родительские итоги SQL не складываются с дочерними.");
        legend.addClassName("tl-payload-legend"); add(legend);
        tree.expand(root);
        PayloadNode failed = expandFailurePath(root);
        tree.select(failed == null ? root : failed);
        showWaterfall(timeline.available());
    }

    private static String describeError(ErrorDetails error) {
        StringBuilder text = new StringBuilder(error.summary());
        if (error.rootCauseType() != null) text.append("\nКорневая причина: ").append(error.rootCauseType());
        if (error.diagnosticCode() != null) text.append("\nКод (").append(error.codeSource()).append("): ")
                .append(error.diagnosticCode());
        if (error.location() != null) text.append("\nМесто в коде: ").append(error.location().className())
                .append('.').append(error.location().methodName());
        for (int index = 0; index < error.causes().size(); index++) {
            var cause = error.causes().get(index);
            if (index == 0) {
                if (!cause.stack().isEmpty()) text.append('\n');
            } else {
                text.append("\n\nПричина: ").append(cause.type());
                if (cause.message() != null) text.append(": ").append(cause.message());
            }
            for (String frame : cause.stack()) text.append("\n    ").append(frame);
        }
        if (error.causeCycle()) text.append("\n\nВ цепочке причин обнаружен цикл.");
        if (error.causesTruncated()) text.append("\nЦепочка причин сокращена.");
        if (error.stackTruncated()) text.append("\nСтек сокращён.");
        if (error.textTruncated()) text.append("\nТекст сокращён.");
        return text.toString();
    }

    private static String describeDenial(AccessDenial denial) {
        var details = new StringBuilder("Код диагностики: ").append(denial.reference());
        if (denial.action() != null) details.append("\nДействие: ").append(denial.action());
        if (denial.reason() != null) details.append("\nПричина: ").append(DiagnosticsNames.denialReason(denial.reason()));
        if (denial.operation() != null) details.append("\nОперация: ").append(DiagnosticsNames.accessOperation(denial.operation()));
        if (denial.key() != null) details.append("\nКлюч проверки: ").append(denial.key());
        if (denial.entity() != null) details.append("\nОбъект: ").append(DiagnosticsNames.entity(denial.entity())).append(" [").append(denial.entity()).append(']');
        if (denial.dimension() != null) details.append("\nИзмерение RLS: ").append(denial.dimension());
        if (denial.dimensionValueId() != null) details.append("\nЗначение ограничения: ").append(denial.dimensionValueId());
        if (denial.message() != null) details.append("\n\n").append(denial.message());
        return details.toString();
    }

    private void showWaterfall(boolean requested) {
        boolean previous = waterfall;
        waterfall = requested && timeline.available();
        tree.getColumnByKey("timeline").setVisible(waterfall);
        tree.getColumnByKey("node").setSortable(!waterfall);
        if (waterfall && !previous) {
            treeSort = List.copyOf(tree.getSortOrder());
            tree.sort(List.of());
        } else if (!waterfall && previous) tree.sort(treeSort);
        for (String key : List.of("self", "sqlCount", "sqlTime")) tree.getColumnByKey(key).setVisible(!waterfall);
        treeMode.getElement().setAttribute("aria-pressed", String.valueOf(!waterfall));
        waterfallMode.getElement().setAttribute("aria-pressed", String.valueOf(waterfall));
        treeMode.getElement().getThemeList().set("primary", !waterfall);
        waterfallMode.getElement().getThemeList().set("primary", waterfall);
        tree.getElement().getClassList().set("tl-service-waterfall", waterfall);
        updateExpansionControl();
        List<String> notices = new ArrayList<>();
        if (waterfall) {
            notices.add("На шкале показаны сервисные вызовы и подтверждённые интервалы JDBC. Штриховка — не покрыто вложенными замерами.");
            if (timeline.durationMs() == 0) notices.add("Длительность операции — 0 мс.");
        } else if (!timeline.available()) {
            notices.add("Водопад недоступен: достоверный интервал операции не сохранён. Доступны дерево и исходные данные.");
        }
        if (!timeline.complete()) {
            timeline.limitations().stream().map(DiagnosticsNames::limitation).distinct().forEach(notices::add);
        }
        timelineNotice.setText(String.join(" ", notices));
        timelineNotice.setVisible(!notices.isEmpty());
    }

    private Div timeAxis() {
        Div axis = new Div(); axis.addClassName("tl-time-axis");
        double duration = timeline.available() ? timeline.durationMs() : 0;
        axis.add(new Span("0"), new Span(number(duration / 2)), new Span(number(duration) + " мс"));
        axis.setTitle("Общая шкала от начала операции: 0 — " + number(duration) + " мс");
        return axis;
    }

    private void installRowNavigation() {
        tree.getElement().addEventListener("payload-row-select", event -> {
            var row = tree.getDataCommunicator().getKeyMapper().get(event.getEventData().get("event.detail.key").asText());
            if (row == null) return;
            if (row.equals(tree.asSingleSelect().getValue())) {
                showSelectedNode();
            } else {
                tree.select(row);
            }
        }).addEventData("event.detail.key");

        tree.getElement().executeJs("""
                const grid = this;
                const stop = event => {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                };
                const select = item => grid.dispatchEvent(new CustomEvent('payload-row-select', {detail: {key: item.key}}));

                // The native hierarchy toggle also reacts to clicks on its label.
                grid.addEventListener('click', event => {
                    if (event.button !== 0 || event.composedPath().some(node => node.part?.contains('toggle'))) return;
                    const {item, section} = grid.getEventContext(event);
                    if (section !== 'body' || !item) return;
                    stop(event);
                    select(item);
                }, true);

                const onKey = event => {
                    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
                    const activation = event.key === 'Enter' || event.key === ' ';
                    if (!activation && (event.type !== 'keydown' || !['ArrowLeft', 'ArrowRight'].includes(event.key))) return;
                    const {item, section, column, expanded, hasChildren} = grid.getEventContext(event);
                    if (section === 'body' && item) {
                        if (activation) {
                            // Suppress native Space keyup as well: it emits a click on the tree toggle.
                            stop(event);
                            if (event.type === 'keydown' && !event.repeat) select(item);
                        } else if (column === $0 && hasChildren && expanded === (event.key === 'ArrowLeft')) {
                            stop(event);
                            if (expanded) grid.collapseItem(item);
                            else grid.expandItem(item);
                        }
                    } else if (activation) {
                        // Vaadin also supports focusing the row itself. Route activation through its first cell.
                        const row = event.composedPath()[0];
                        if (!row.part?.contains('body-row')) return;
                        stop(event);
                        if (event.type === 'keydown' && !event.repeat) row.cells[0]?.click();
                    }
                };
                grid.addEventListener('keydown', onKey, true);
                grid.addEventListener('keyup', onKey, true);
                """, tree.getColumnByKey("node").getElement());
    }

    Div timelineCell(PayloadNode row) {
        Div track = new Div(); track.addClassName("tl-time-track");
        ServiceTimeline.Interval interval = row.interval();
        if (timeline.available() && row.sql() && !row.segments().isEmpty()) {
            String label = row.label() + " · сумма JDBC " + timingNumber(row.totalMs()) + " мс" +
                    (row.statement() == null ? " · сегментов " + row.segments().size() : "");
            describeTrack(track, label);
            for (var segment : row.segments()) {
                track.add(timelineBar(segment.startMs(), segment.endMs(), "tl-time-sql",
                        "JDBC · " + boundsText(segment)));
            }
            return track;
        }
        if (interval == null || !interval.drawable() || !timeline.available()) {
            track.addClassName("tl-time-unknown");
            track.setText(row.sql() ? unavailableSql(row) : interval == null ? "—" : "Интервал неизвестен");
            return track;
        }
        String description = row.label() + " · " + boundsText(new OperationTimeline.Range(interval.startMs(), interval.endMs()))
                + " · всего " + timingNumber(row.totalMs()) + " мс";
        if (!interval.limitations().isEmpty()) description += ". " + String.join(" ", interval.limitations().stream()
                .map(DiagnosticsNames::limitation).distinct().toList());
        if (!row.segments().isEmpty()) description += ". Непокрытых промежутков: " + row.segments().size();
        describeTrack(track, description);
        Span bar = timelineBar(interval.startMs(), interval.endMs(), null, description);
        if (row.failed()) bar.addClassName("tl-time-failed");
        if (!interval.limitations().isEmpty()) bar.addClassName("tl-time-limited");
        track.add(bar);
        for (var gap : row.segments()) {
            track.add(timelineBar(gap.startMs(), gap.endMs(), "tl-time-gap",
                    "Не покрыто вложенными замерами · " + boundsText(gap)));
        }
        return track;
    }

    private static void describeTrack(Div track, String description) {
        track.setTitle(description); track.getElement().setAttribute("role", "img");
        track.getElement().setAttribute("aria-label", description);
    }

    private Span timelineBar(double start, double end, String kind, String description) {
        Span bar = new Span(); bar.addClassName("tl-time-bar");
        if (kind != null) bar.addClassName(kind);
        bar.setTitle(description);
        double scale = timeline.durationMs();
        double left = scale == 0 ? 0 : start / scale * 100;
        double width = scale == 0 ? 0 : (end - start) / scale * 100;
        bar.getStyle().set("left", left + "%").set("width", width + "%");
        if (width == 0 && left == 100) bar.getStyle().set("transform", "translateX(-100%)");
        return bar;
    }

    private static String unavailableSql(PayloadNode row) {
        boolean recorded = row.statement() == null
                ? row.children().stream().map(PayloadNode::statement).anyMatch(PayloadTreeView::hasRecordedBounds)
                : hasRecordedBounds(row.statement());
        return recorded ? "Положение SQL недостоверно" : "Начало SQL не записано";
    }

    private static boolean hasRecordedBounds(OperationDetails.Statement sql) {
        return sql != null && (sql.startMs() != null || sql.endMs() != null || sql.limitations().contains("INVALID_SQL_INTERVAL"));
    }

    private static String boundsText(OperationTimeline.Range range) {
        return timingNumber(range.startMs()) + " — " + timingNumber(range.endMs()) + " мс";
    }

    private void metric(String key, String title, com.vaadin.flow.function.ValueProvider<PayloadNode, String> value) {
        tree.addColumn(value).setKey(key).setHeader(title).setWidth("82px").setFlexGrow(0)
                .setResizable(true).setTextAlign(ColumnTextAlign.END);
    }

    private PayloadNode expandFailurePath(PayloadNode node) {
        for (PayloadNode child : node.children()) {
            PayloadNode failed = expandFailurePath(child);
            if (failed != null) { tree.expand(node); return failed; }
        }
        return node.failed() ? node : null;
    }

    private void toggleInspector(InspectorMode mode) {
        inspectorMode = inspectorMode == mode ? InspectorMode.NODE : mode;
        updateDetail();
    }

    private void showSelectedNode() {
        inspectorMode = InspectorMode.NODE;
        updateDetail();
    }

    private void updateDetail() {
        boolean rawMode = inspectorMode == InspectorMode.RAW;
        boolean summaryMode = inspectorMode == InspectorMode.SQL_SUMMARY;
        raw.setText(rawMode ? "Выбранный узел" : "Исходный JSON");
        sqlSummaryButton.getElement().setAttribute("aria-pressed", Boolean.toString(summaryMode));
        sqlSummaryButton.getElement().getThemeList().set("primary", summaryMode);
        detail.setLabel(summaryMode ? "Сводка SQL" : "Подробности выбранного узла");
        PayloadNode selected = tree.asSingleSelect().getValue();
        var statement = inspectorMode == InspectorMode.NODE && selected != null ? selected.statement() : null;
        sqlDuration.setVisible(statement != null);
        if (statement != null) sqlDuration.setText("Длительность SQL: " + timingNumber(statement.durationMs()) + " мс");
        detail.setValue(switch (inspectorMode) {
            case RAW -> payload;
            case SQL_SUMMARY -> sqlSummaryText;
            case NODE -> selected == null ? "Выберите узел дерева." : selected.detail();
        });
    }

    private void toggleExpanded() {
        if (!expanded) divider = split.getSplitterPosition();
        expanded = !expanded;
        master.setVisible(!expanded);
        split.setSplitterPosition(expanded ? 0 : divider);
        split.getElement().getClassList().set("tl-details-expanded", expanded);
        updateExpansionControl();
    }

    private void updateExpansionControl() {
        expand.setText(expanded ? (waterfall ? "Вернуть водопад" : "Вернуть дерево") : "Развернуть подробности");
        expand.getElement().setAttribute("aria-expanded", String.valueOf(expanded));
    }

    private static PayloadNode node(OperationDetails.Node node, ServiceTimeline.Interval interval,
                                    OperationTimeline.Breakdown breakdown, boolean legacy, String error,
                                    OperationDetails.SqlSummary summary, Map<OperationDetails.Node, PayloadNode> owners) {
        List<PayloadNode> children = new ArrayList<>();
        for (int i = 0; i < node.children().size(); i++) {
            children.add(node(node.children().get(i), interval.children().get(i), breakdown.children().get(i), legacy, null, summary, owners));
        }
        if (!node.statements().isEmpty()) {
            List<PayloadNode> queries = queries(node.statements(), breakdown);
            if (breakdown.positionedSql().isEmpty() && breakdown.sql().groups().isEmpty()) {
                String info = "SQL этого узла: измерено " + number(node.ownSql().count())
                        + " исполнений, сохранено подробностей: " + queries.size()
                        + ".\nСуммарное время SQL: " + number(node.ownSql().totalMs())
                        + " мс. Это сумма исполнений, а не непрерывный интервал.";
                children.add(new PayloadNode("Сохранённые SQL этого узла", info, queries,
                        node.ownSql().totalMs(), null, node.ownSql().count(), node.ownSql().totalMs(), false,
                        UUID.randomUUID().toString(), null, true));
            } else {
                children.addAll(queries);
            }
        }
        children.sort(Comparator.comparing(PayloadTreeView::startOnScale, Comparator.nullsLast(Double::compareTo)));
        if (node.entityData() != null) children.add(new PayloadNode("Снимок записи на момент операции", node.entityData(), List.of()));
        OperationDetails.SqlStats sql = legacy ? node.ownSql() : node.sql();
        StringBuilder description = new StringBuilder(DiagnosticsNames.operation(node.name()))
                .append("\nТехническое имя: ").append(node.name())
                .append("\nВсего: ").append(number(node.durationMs())).append(" мс")
                .append("\nСвоё: ").append(number(node.selfMs())).append(" мс")
                .append("\nНачало от старта операции: ").append(number(node.startMs())).append(" мс")
                .append("\nОкончание от старта операции: ").append(number(interval.drawable() ? interval.endMs() : null)).append(" мс")
                .append("\nSQL поддерева: ").append(number(node.sql().count())).append(" · ").append(number(node.sql().totalMs())).append(" мс")
                .append("\nСобственные SQL: ").append(number(node.ownSql().count())).append(" · ").append(number(node.ownSql().totalMs())).append(" мс")
                .append("\nПокрытие собственных JDBC · ").append(coverageText(breakdown.sql().coverage()));
        if (!breakdown.uncovered().isEmpty()) {
            description.append("\n\nНе покрыто вложенными замерами");
            for (var gap : breakdown.uncovered()) description.append("\n").append(boundsText(gap));
            if (breakdown.sql().coverage().positioned() != breakdown.sql().coverage().saved()
                    || breakdown.sql().coverage().missingDetails() == null || breakdown.sql().coverage().missingDetails() > 0) {
                description.append("\nЭти промежутки могут включать JDBC без подтверждённых интервалов.");
            }
        }
        if (node.spanId() != null) description.append("\nУзел: ").append(node.spanId())
                .append(" · родитель: ").append(node.parentSpanId() == null ? "корень" : node.parentSpanId());
        if (node.failed()) description.append("\nСбой узла: ").append(error == null ? "текст причины в этом узле не записан" : error);
        if (node.ownSql().count() != null && node.ownSql().count() > 0 && node.statements().isEmpty()) {
            description.append(summary == null
                    ? "\n\nТексты SQL не записаны. Счётчики доступны. Для следующего выполнения включите краткую трассировку и повторите действие."
                    : "\n\nИнтервалы отдельных SQL не сохранены. Данные по операции доступны в разделе «Сводка SQL».");
        }
        var limitations = new LinkedHashSet<>(node.limitations());
        limitations.addAll(breakdown.limitations());
        limitations.stream().map(DiagnosticsNames::limitation).distinct().forEach(text -> description.append("\n").append(text));
        node.context().forEach((key, value) -> description.append("\n").append(contextLabel(key)).append(": ").append(value));
        var result = new PayloadNode((node.failed() ? "Ошибка: " : "") + DiagnosticsNames.operation(node.name()),
                description.toString(), children, node.durationMs(), node.selfMs(), sql.count(), sql.totalMs(), node.failed(),
                UUID.randomUUID().toString(), interval, false, null, breakdown.uncovered());
        owners.put(node, result);
        return result;
    }

    boolean selectOwner(OperationDetails.Node owner) {
        PayloadNode target = owners.get(owner);
        if (target == null) return false;
        if (expanded) toggleExpanded();
        expandPath(root, target);
        tree.select(target); showSelectedNode(); tree.scrollToItem(target);
        return true;
    }

    private boolean expandPath(PayloadNode current, PayloadNode target) {
        if (current == target) return true;
        for (var child : current.children()) {
            if (expandPath(child, target)) { tree.expand(current); return true; }
        }
        return false;
    }

    private static List<PayloadNode> queries(List<OperationDetails.Statement> source, OperationTimeline.Breakdown breakdown) {
        var positioned = new java.util.HashSet<String>();
        for (var sql : breakdown.positionedSql()) positioned.add(sql.executionId());
        List<PayloadNode> rows = new ArrayList<>();
        for (var group : breakdown.sql().groups()) {
            if (group.count() == 1) {
                var sql = group.executions().getFirst();
                rows.add(executionRow(sql, positioned.contains(sql.executionId())));
                continue;
            }
            List<PayloadNode> executions = group.executions().stream()
                    .map(sql -> executionRow(sql, positioned.contains(sql.executionId()))).toList();
            String text = group.executions().stream().filter(sql -> !sql.textTruncated())
                    .findFirst().map(PayloadTreeView::sqlText).orElseGet(() -> sqlText(group.executions().getFirst()));
            String detail = "Сохранено исполнений: " + group.count()
                    + "\nСумма JDBC: " + timingNumber(group.sumMs()) + " мс"
                    + "\nМаксимум JDBC: " + timingNumber(group.maxMs()) + " мс"
                    + "\nДиапазон: " + timingNumber(group.rangeMs()) + " мс"
                    + (group.range() == null ? "" : " (" + boundsText(group.range()) + ")")
                    + (group.partial() ? "\nПоказатели относятся к сохранённым исполнениям. Диапазон учитывает подтверждённые сегменты." : "")
                    + "\n\n" + text;
            rows.add(new PayloadNode("SQL ×" + group.count() + " · " + sqlCaption(text), detail, executions,
                    group.sumMs(), null, group.count(), group.sumMs(), false, UUID.randomUUID().toString(),
                    null, true, null, group.segments().stream().map(PayloadTreeView::sqlRange).toList()));
        }
        for (var sql : breakdown.sql().ungroupedExecutions()) rows.add(executionRow(sql, positioned.contains(sql.executionId())));
        var registration = new HashMap<String, Integer>();
        for (int i = 0; i < source.size(); i++) registration.putIfAbsent(source.get(i).executionId(), i);
        rows.sort(Comparator.comparing(PayloadTreeView::startOnScale, Comparator.nullsLast(Double::compareTo))
                .thenComparingInt(row -> registration.getOrDefault((row.statement() != null ? row : row.children().getFirst())
                        .statement().executionId(), Integer.MAX_VALUE)));
        return rows;
    }

    private static PayloadNode executionRow(OperationDetails.Statement sql, boolean positioned) {
        String text = sqlText(sql);
        String detail = text;
        if (sql.hasInterval()) {
            detail = "Начало от старта операции: " + timingNumber(sql.startMs()) + " мс\nОкончание: "
                    + timingNumber(sql.endMs()) + " мс\nИсполнение: " + sql.executionId()
                    + (sql.batch() ? "\nBatch: один вызов executeBatch; число строк здесь не измеряется." : "")
                    + (positioned ? "" : "\nИнтервал сохранён. Положение в разбивке узла недостоверно.") + "\n\n" + text;
        }
        if (sql.textTruncated()) detail += "\n\nТекст SQL сокращён при записи.";
        if (!sql.hasInterval() && hasRecordedBounds(sql)) {
            detail += "\n\nИнтервал SQL недостоверен. " + String.join(" ", sql.limitations().stream()
                    .map(DiagnosticsNames::limitation).distinct().toList());
        }
        return new PayloadNode((sql.batch() ? "SQL batch · " : "SQL · ") + sqlCaption(text), detail, List.of(),
                sql.durationMs(), null, 1, sql.durationMs(), false, UUID.randomUUID().toString(),
                null, true, sql, positioned ? List.of(sqlRange(sql)) : List.of());
    }

    private static OperationTimeline.Range sqlRange(OperationDetails.Statement sql) {
        return new OperationTimeline.Range(sql.startMs(), sql.endMs());
    }

    private static String sqlText(OperationDetails.Statement sql) {
        return sql.text() == null || sql.text().isBlank() ? "Текст SQL не записан." : sql.text();
    }

    private static String sqlCaption(String text) {
        String caption = text.replaceAll("\\s+", " ");
        return caption.length() > 100 ? caption.substring(0, 100) + "…" : caption;
    }

    private static Double startOnScale(PayloadNode row) {
        if (row.sql() && !row.segments().isEmpty()) return row.segments().getFirst().startMs();
        return row.interval() != null && row.interval().drawable() ? row.interval().startMs() : null;
    }

    private static String coverageText(OperationTimeline.SqlCoverage coverage) {
        return "измерено " + number(coverage.measured()) + " · сохранено " + number(coverage.saved())
                + " · с интервалом " + number(coverage.withIntervals())
                + (coverage.positioned() == coverage.withIntervals() ? "" : " · на шкале " + number(coverage.positioned()))
                + " · с текстом " + number(coverage.withText())
                + " · пропущено подробностей " + number(coverage.missingDetails())
                + (coverage.truncatedTexts() == 0 ? "" : " · сокращено текстов " + number(coverage.truncatedTexts()))
                + (coverage.limited() ? ". Сохранённые подробности ограничены." : "");
    }

    private static String summaryCoverage(OperationDetails.SqlSummary summary) {
        String coverage = "измерено " + number(summary.measuredExecutions());
        if (!summary.examplesEnabled()) return coverage + " · сбор примеров отключён";
        var repeated = summary.repeatedSql();
        int examples = summary.slowSql().size();
        if (repeated != null && repeated.example() != null && !summary.slowSql().contains(repeated.example())) examples++;
        return coverage + " · сохранено примеров " + number(examples) + " · интервалы SQL не записаны"
                + (summary.partial() ? " · подробности сбора ограничены" : "");
    }

    private static String describeSqlSummary(OperationDetails.SqlSummary summary, OperationDetails.Node root) {
        var text = new StringBuilder("Измерено вызовов JDBC: ").append(number(summary.measuredExecutions()))
                .append("\nУчтено шаблонов: ").append(number(summary.trackedTemplates()));
        if (!summary.examplesEnabled()) text.append("\nСбор примеров SQL отключён.");
        if (summary.executionsWithoutText() > 0) {
            text.append("\nВызовов без текста SQL: ").append(number(summary.executionsWithoutText()));
        }
        if (summary.executionsWithoutTemplateBudget() > 0) {
            text.append("\nВызовов без учёта шаблона из-за лимита: ")
                    .append(number(summary.executionsWithoutTemplateBudget()));
        }
        if (summary.examplesOmitted()) text.append("\nЧасть примеров недоступна.");
        var repeated = summary.repeatedSql();
        var repeatedExample = repeated == null ? null : repeated.example();
        if (repeated != null) {
            text.append("\n\nСамый частый из учтённых шаблонов")
                    .append("\nВыполнений: ").append(number(repeated.count()))
                    .append(" · сумма JDBC: ").append(timingNumber(repeated.totalMs())).append(" мс")
                    .append(" · максимум: ").append(timingNumber(repeated.maxMs())).append(" мс");
            if (repeated.multipleSpans()) text.append("\nПовторы встречаются в нескольких узлах.");
            if (repeatedExample == null) text.append("\nПример SQL недоступен.");
            else text.append("\nТекст и узел — в примере №").append(repeatedExample.ordinal()).append(" ниже.");
        }
        if (!summary.slowSql().isEmpty()) {
            text.append("\n\nСамые медленные выполнения");
            for (var example : summary.slowSql()) appendSqlExample(text, example, root);
        }
        if (repeatedExample != null && !summary.slowSql().contains(repeatedExample)) {
            text.append("\n\nПример повторяющегося шаблона");
            appendSqlExample(text, repeatedExample, root);
        }
        return text.toString();
    }

    private static void appendSqlExample(StringBuilder text, OperationDetails.SqlExample example,
                                         OperationDetails.Node root) {
        text.append("\n\nПример №").append(example.ordinal()).append(" · ")
                .append(timingNumber(example.durationMs())).append(" мс");
        if (example.batch()) text.append(" · один вызов executeBatch");
        String source = spanName(root, example.spanId());
        text.append("\nУзел выполнения: ").append(source == null ? "имя не сохранено" : DiagnosticsNames.operation(source));
        text.append(" · ").append(example.spanId());
        text.append("\n").append(example.text() == null || example.text().isBlank() ? "Текст SQL не записан." : example.text());
        if (example.textTruncated()) text.append("\nТекст SQL сокращён при записи.");
    }

    private static String spanName(OperationDetails.Node node, String spanId) {
        if (spanId.equals(node.spanId())) return node.name();
        for (var child : node.children()) {
            String name = spanName(child, spanId);
            if (name != null) return name;
        }
        return null;
    }

    static String contextLabel(String key) {
        return DiagnosticsNames.contextLabel(key);
    }

    static String number(Number value) {
        return formatNumber(value, 2);
    }

    private static String timingNumber(Number value) {
        return formatNumber(value, 6);
    }

    private static String formatNumber(Number value, int precision) {
        if (value == null) return "—";
        NumberFormat format = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"));
        format.setMaximumFractionDigits(precision);
        return format.format(value);
    }

    TreeGrid<PayloadNode> tree() { return tree; }
    TextArea detail() { return detail; }
    PayloadNode root() { return root; }
    Button expandButton() { return expand; }
    Button rawButton() { return raw; }
    SplitLayout split() { return split; }
    Button treeModeButton() { return treeMode; }
    Button waterfallModeButton() { return waterfallMode; }
    boolean isWaterfall() { return waterfall; }
    Span timelineNotice() { return timelineNotice; }
}
