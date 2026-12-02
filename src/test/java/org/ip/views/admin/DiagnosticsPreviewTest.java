package org.ip.views.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.VaadinSessionState;
import com.vaadin.flow.server.VaadinResponse;
import com.vaadin.flow.server.streams.DownloadEvent;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.TraceService.StartAvailability;
import org.ipro.telemetry.core.AsyncEventSink;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.ipro.telemetry.core.NoopEventSink;
import org.ipro.telemetry.core.RetentionPurgeJob;
import org.ipro.telemetry.core.TelemetryBridge;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.TraceServiceImpl;
import org.ipro.telemetry.model.OperationLogEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** PР0: the same saved measurements must survive rendering and navigation unchanged. */
class DiagnosticsPreviewTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TRACE = "715398cc-1234-4567-8901-123456789abc";

    @AfterEach void clearUi() { UI.setCurrent(null); VaadinSession.setCurrent(null); }

    @Test void structuredUiErrorShowsCauseCodeAndLocationWhileKeepingTheOriginalPayload() {
        var root = new java.sql.SQLException("Повтор ключа", "23505");
        root.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.ip.example.ItemService", "save", "ItemService.java", 45)
        });
        var error = org.ipro.telemetry.api.ErrorDetails.capture(new IllegalStateException("Сбой сохранения", root));
        var occurrence = new org.ipro.telemetry.api.ErrorOccurrences.Reference("case-1", "operation-1", TRACE, Instant.EPOCH);
        String payload = error.standalonePayload(occurrence);
        var view = view(payload);

        assertThat(view.detail().getValue()).contains("Случай ошибки: case-1", "Сбой сохранения", "Корневая причина: java.sql.SQLException",
                "Код (SQLSTATE): 23505", "Место в коде: org.ip.example.ItemService.save", "Повтор ключа");
        view.rawButton().click();
        assertThat(view.detail().getValue()).isEqualTo(payload);
    }

    @Test void savedOmissionFlagShowsAWarningInOperationAndStandaloneErrors() throws Exception {
        var payload = (ObjectNode) JSON.readTree(savedTree(true));
        payload.put("errorDetailsOmitted", true).put("errorMessage", "Сбой сохранения");
        for (String json : new String[]{payload.toString(), """
                {"errorDetailsOmitted":true,"occurrenceId":"case-1","occurredAt":"2026-11-27T08:05:06Z"}
                """}) {
            var view = view(json);
            assertThat(view.getChildren().filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText))
                    .anyMatch(text -> text.contains("Подробности ошибки пропущены из-за ограничения размера записи."));
        }
    }

    @Test void denialDetailsAndExactCodeSearchUseTheSavedReference() {
        var view = view("""
                {"traceId":"%s","accessDenial":{"source":"rls","reason":"RLS_DENIED","operation":"UPDATE",
                "key":"RLS:JOURNAL","action":"Сохранение","reference":"%s","dimension":"JOURNAL",
                "dimensionValueId":27,"entity":"Document"}}
                """.formatted(TRACE, TRACE));
        assertThat(view.root().label()).isEqualTo("Отказ");
        assertThat(view.detail().getValue()).contains(TRACE, "RLS_DENIED", "UPDATE", "RLS:JOURNAL",
                "Сохранение", "Document", "Измерение RLS: JOURNAL", "Значение ограничения: 27");
        var state = new DiagnosticsState();
        state.exactId(" " + TRACE + " ");
        var panel = new JournalPanel(mock(org.ipro.telemetry.api.OperationJournal.class), state);
        assertThat(panel.filter().exactId()).isEqualTo(TRACE);
        assertThat(panel.filter().from()).isEqualTo(state.period().from());
    }

    @Test void nested10080And60RemainNestedWith20And20And60SelfTime() {
        var view = view(savedTree(false));
        var root = view.root();
        var child = root.children().getFirst();
        var grandchild = child.children().getFirst();
        assertThat(root.totalMs()).isEqualTo(100.0);
        assertThat(child.totalMs()).isEqualTo(80.0);
        assertThat(grandchild.totalMs()).isEqualTo(60.0);
        assertThat(Stream.of(root, child, grandchild).map(PayloadTreeView.PayloadNode::selfMs))
                .containsExactly(20.0, 20.0, 60.0);
        assertThat(root.sqlCount()).isEqualTo(4);
        assertThat(child.sqlCount()).isEqualTo(3);
        assertThat(grandchild.sqlCount()).isEqualTo(2);
        assertThat(root.sqlMs()).isEqualTo(14.0);
        assertThat(view.tree().getColumns()).extracting(column -> column.getKey())
                .containsExactly("node", "timeline", "total", "self", "sqlCount", "sqlTime");
        assertThat(view.tree().getThemeNames()).contains("compact");
        assertThat(view.split().getOrientation()).isEqualTo(SplitLayout.Orientation.HORIZONTAL);
        assertThat(root.label()).isEqualTo("Чтение страницы списка «Номенклатура»");
    }

    @Test void savedSqlCanBeSelectedAndCopiedInFullWithoutInventingAnInterval() {
        var view = view(savedTree(false));
        var b = view.root().children().getFirst().children().getFirst();
        var sqlGroup = b.children().getFirst();
        assertThat(sqlGroup.detail()).contains("измерено 2", "сохранено подробностей: 1", "не непрерывный интервал");
        var sql = sqlGroup.children().getFirst();
        view.tree().select(sql);
        assertThat(view.detail().getValue()).isEqualTo("select id, name from nomenclature where id = ?");
        assertThat(view.detail().isReadOnly()).isTrue();
        assertThat(view.root().detail()).contains("Тексты SQL не записаны", "Собственные SQL: 1");
    }

    @Test void l1SummaryShowsSavedExamplesAndRepeatStatsWithoutAddingWaterfallRows() throws Exception {
        var payload = l1Tree().toString();
        var view = view(payload);
        assertThat(view.root().detail()).contains("Данные по операции доступны в разделе «Сводка SQL».");
        assertThat(view.root().children().getFirst().children().getFirst().children()).isEmpty();
        assertThat(view.getChildren().filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText))
                .anyMatch(text -> text.contains("измерено 4 · сохранено примеров 2 · интервалы SQL не записаны"));

        var selected = view.tree().asSingleSelect().getValue();
        var summary = button(view, "Сводка SQL");
        summary.click();
        assertThat(view.detail().getLabel()).isEqualTo("Сводка SQL");
        assertThat(view.detail().getValue()).contains("Самые медленные выполнения", "Пример №2 · 0,125 мс",
                "Узел выполнения: ", "· b", "Текст SQL сокращён при записи.", "один вызов executeBatch",
                "Текст SQL не записан.", "Вызовов без текста SQL: 1", "Вызовов без учёта шаблона из-за лимита: 1",
                "Самый частый из учтённых шаблонов", "Выполнений: 2 · сумма JDBC: 0,25 мс · максимум: 0,125 мс",
                "Повторы встречаются в нескольких узлах.", "Текст и узел — в примере №2 ниже.")
                .containsOnlyOnce("select item from example where id = ?");
        assertThat(view.detail().getValue().indexOf("Самый частый из учтённых шаблонов"))
                .isLessThan(view.detail().getValue().indexOf("Самые медленные выполнения"));
        assertThat(summary.getElement().getAttribute("aria-pressed")).isEqualTo("true");
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(selected);
        view.rawButton().click();
        assertThat(view.detail().getValue()).isEqualTo(payload);
        summary.click();
        view.tree().select(view.root().children().getFirst());
        assertThat(summary.getElement().getAttribute("aria-pressed")).isEqualTo("false");
        assertThat(view.detail().getLabel()).isEqualTo("Подробности выбранного узла");
    }

    @Test void l1SummaryDistinguishesOmittedDisabledAndMissingData() throws Exception {
        var payload = l1Tree();
        var saved = payload.withObject("/sqlSummary");
        saved.putArray("slowSql");
        saved.put("examplesOmitted", true);
        saved.withObject("/repeatedSql").remove("exampleOrdinal");
        var omitted = view(payload.toString());
        button(omitted, "Сводка SQL").click();
        assertThat(omitted.detail().getValue()).contains("Часть примеров недоступна.", "Выполнений: 2",
                "Пример SQL недоступен.").doesNotContain("Самые медленные выполнения");

        saved.put("examplesEnabled", false);
        saved.remove(java.util.List.of("examplesOmitted", "repeatedSql"));
        var disabled = view(payload.toString());
        button(disabled, "Сводка SQL").click();
        assertThat(disabled.detail().getValue()).contains("Измерено вызовов JDBC: 4", "Сбор примеров SQL отключён.");

        assertThat(walk(view(savedTree(false))).filter(Button.class::isInstance).map(Button.class::cast).map(Button::getText))
                .doesNotContain("Сводка SQL");
    }

    @Test void selectedSqlShowsSubMillisecondDurationWithAndWithoutRecordedBounds() throws Exception {
        for (boolean hasInterval : new boolean[]{false, true}) {
            var payload = (ObjectNode) JSON.readTree(savedTree(false));
            var sql = (ObjectNode) payload.path("children").get(0).path("children").get(0).path("sql").get(0);
            sql.put("ms", 0.001);
            if (hasInterval) sql.put("startMs", 25).put("endMs", 25.001).put("executionId", "sql-1");
            var view = view(payload.toString());
            var service = view.root().children().getFirst().children().getFirst();
            var row = service.children().getFirst();
            view.tree().select(hasInterval ? row : row.children().getFirst());

            var duration = walk(view.split().getSecondaryComponent()).filter(Span.class::isInstance)
                    .map(Span.class::cast).filter(span -> span.getText().startsWith("Длительность SQL:")).findFirst().orElseThrow();
            assertThat(duration.isVisible()).isTrue();
            assertThat(duration.getText()).isEqualTo("Длительность SQL: 0,001 мс");
            assertThat(view.detail().getValue()).contains("select id, name from nomenclature where id = ?");
            view.rawButton().click();
            assertThat(duration.isVisible()).isFalse();
            assertThat(view.detail().getValue()).isEqualTo(payload.toString());
            view.rawButton().click();
            assertThat(duration.isVisible()).isTrue();
            view.tree().select(service);
            assertThat(duration.isVisible()).isFalse();
        }
    }

    @Test void identicalSqlSamplesAndIdenticalLegacyFramesStaySeparateTreeItems() throws Exception {
        ObjectNode payload = (ObjectNode) JSON.readTree(savedTree(false));
        ObjectNode a = (ObjectNode) payload.path("children").get(0);
        ObjectNode b = (ObjectNode) a.path("children").get(0);
        var statements = (com.fasterxml.jackson.databind.node.ArrayNode) b.path("sql");
        statements.add(statements.get(0).deepCopy());
        b.put("ownSqlTotalMs", 10).put("sqlTotalMs", 10);
        a.put("sqlTotalMs", 14); payload.put("sqlTotalMs", 17);
        var view = view(payload.toString());
        var group = view.root().children().getFirst().children().getFirst().children().getFirst();
        assertThat(view.tree().getTreeData().getChildren(group)).hasSize(2);
        assertThat(group.children().get(0)).isNotEqualTo(group.children().get(1));
        view.tree().select(group.children().get(1));
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(group.children().get(1));
        var legacy = view("{\"name\":\"old\",\"children\":[{\"name\":\"same\"},{\"name\":\"same\"}]}");
        assertThat(legacy.tree().getTreeData().getChildren(legacy.root())).hasSize(2);
    }

    @Test void maximumRecordedDepthRemainsNavigableWithoutRecursiveItemHashing() {
        ObjectNode root = node("0", null, "root", 0, 500, 1, 0, 0, 0, 0, false);
        root.put("schemaVersion", 2);
        ObjectNode parent = root;
        for (int depth = 1; depth < 500; depth++) {
            ObjectNode child = node("" + depth, "" + (depth - 1), "nested", depth, 500 - depth, 1, 0, 0, 0, 0, false);
            parent.putArray("children").add(child); parent = child;
        }
        var view = view(root.toString());
        var node = view.root(); int count = 1;
        while (!node.children().isEmpty()) { node = node.children().getFirst(); count++; }
        assertThat(count).isEqualTo(500);
        view.tree().select(node);
        assertThat(view.detail().getValue()).contains("Узел: 499");
    }

    @Test void expandAndRawViewKeepSelectionAndRestoreSplitterPosition() {
        String payload = savedTree(false);
        var view = view(payload);
        var selected = view.root().children().getFirst();
        view.tree().select(selected);
        view.split().setSplitterPosition(57);
        view.expandButton().click();
        assertThat(view.split().getPrimaryComponent().isVisible()).isFalse();
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(selected);
        view.rawButton().click();
        assertThat(view.detail().getValue()).isEqualTo(payload);
        view.rawButton().click();
        assertThat(view.detail().getValue()).isEqualTo(selected.detail());
        view.expandButton().click();
        assertThat(view.split().getPrimaryComponent().isVisible()).isTrue();
        assertThat(view.split().getSplitterPosition()).isEqualTo(57);
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(selected);
    }

    @Test void failureSelectsDeepestRecordedFailingNodeAndExpandsItsAncestors() {
        var view = view(savedTree(true));
        var a = view.root().children().getFirst();
        var b = a.children().getFirst();
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(b);
        assertThat(view.tree().isExpanded(a)).isTrue();
        assertThat(b.label()).startsWith("Ошибка:");
        assertThat(view.tree().getPartNameGenerator().apply(b)).isEqualTo("tl-row-error");
        assertThat(view.detail().getValue()).contains("текст причины в этом узле не записан");
    }

    @Test void legacyChildrenStayFlatAndUnknownSelfAndSubtreeSqlAreNeverZero() {
        var view = view("""
                {"name":"old","durationMs":100,"sqlCount":1,"sqlTotalMs":3,
                 "children":[{"name":"A","durationMs":80,"sqlCount":1},
                             {"name":"B","durationMs":60,"sqlCount":2}]}
                """);
        assertThat(view.root().children()).hasSize(2).allSatisfy(child -> {
            assertThat(child.children()).isEmpty();
            assertThat(child.selfMs()).isNull();
        });
        assertThat(view.root().selfMs()).isNull();
        assertThat(view.root().sqlCount()).isEqualTo(1);
        assertThat(view.root().detail()).contains("Своё: —", "SQL поддерева: —", "Старый формат");
        assertThat(PayloadTreeView.number(null)).isEqualTo("—");
    }

    @Test void genericAndInvalidEventsAndEmptyPayloadRemainAccessible() {
        String generic = "{\"access\":\"denied\",\"resource\":\"Nomenclature\"}";
        assertThat(view(generic).detail().getValue()).isEqualTo(generic);
        assertThat(view("{broken").detail().getValue()).isEqualTo("{broken");
        assertThat(view(null).detail().getValue()).isEqualTo("Подробности не сохранены.");
        var future = view("{\"schemaVersion\":99,\"name\":\"future\",\"durationMs\":10}");
        assertThat(future.root().selfMs()).isNull();
        assertThat(future.root().detail()).contains("Версия данных не поддерживается");
    }

    @Test void timestampUsesFullDateMillisecondsAndMoscowRegardlessOfHostZone() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            assertThat(TelemetryUi.formatTime(Instant.parse("2026-11-27T08:05:06.123Z")))
                    .isEqualTo("27.11.2026 11:05:06.123");
            assertThat(TelemetryUi.formatTime(null)).isEmpty();
        } finally { TimeZone.setDefault(previous); }
    }

    @Test void journalDetailsPreserveSelectedRowFilterAndSortWhenDialogCloses() throws Exception {
        UI ui = testUi();
        var operations = mock(org.ipro.telemetry.api.OperationJournal.class);
        when(operations.search(any(), any())).thenAnswer(call -> org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var key = new org.ipro.telemetry.api.OperationJournal.Key(null, null, null, 7L);
        var row = new org.ipro.telemetry.api.OperationJournal.Row(key, 7, 7, Instant.now(), "ACTION", "admin", "save:Nomenclature",
                "Nomenclature", "1", 100.0, 4, 2.0, org.ipro.telemetry.api.OperationJournal.Outcome.OK, false, 1, TRACE, null, null, null);
        when(operations.details(eq(key), any())).thenReturn(java.util.Optional.of(new org.ipro.telemetry.api.OperationJournal.Details(
                row, 7L, l1Tree().toString(), org.springframework.data.domain.Page.empty())));
        when(operations.locate(any(),any(),eq(key))).thenReturn(java.util.Optional.of(new org.ipro.telemetry.api.OperationJournal.Position(row,0,1)));
        var panel = new JournalPanel(operations);
        ui.add(panel);
        Button details = button(panel, "Подробности");
        Button copy = button(panel, "Копировать Trace ID");
        assertThat(details.isEnabled()).isFalse();
        assertThat(copy.isEnabled()).isFalse();
        panel.showTrace(TRACE); panel.grid().select(row);
        var sort = panel.grid().getSortOrder();
        assertThat(copy.isEnabled()).isTrue();
        details.click();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        Dialog dialog = walk(ui).filter(Dialog.class::isInstance).map(Dialog.class::cast).findFirst().orElseThrow();
        assertThat(dialog.isOpened()).isTrue();
        assertThat(walk(dialog).filter(PayloadTreeView.class::isInstance)).hasSize(1);
        button(dialog, "Сводка SQL").click();
        var view = (PayloadTreeView) walk(dialog).filter(PayloadTreeView.class::isInstance).findFirst().orElseThrow();
        assertThat(view.detail().getValue()).contains("Самый частый из учтённых шаблонов");
        dialog.getHeader().getElement().getChildren().map(com.vaadin.flow.dom.Element::getComponent)
                .flatMap(java.util.Optional::stream).filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> "Развернуть".equals(b.getElement().getAttribute("aria-label"))).findFirst().orElseThrow().click();
        assertThat(dialog.getHeight()).isEqualTo("100vh");
        footerButton(dialog, "Закрыть").click();
        assertThat(dialog.isOpened()).isFalse();
        assertThat(panel.grid().asSingleSelect().getValue()).isSameAs(row);
        assertThat(panel.grid().getSortOrder()).isEqualTo(sort);
        assertThat(panel.filter().traceId()).isEqualTo(TRACE);
        assertThat(panel.grid().getColumnByKey("startedAt")).isNotNull();
        assertThat(panel.grid().getColumnByKey("time")).isNull();
        verify(operations).details(eq(key), any());
        panel.grid().deselectAll();
        assertThat(details.isEnabled()).isFalse();
    }

    @Test void namesTranslateKnownActionsAndKeepUnknownNamesForInvestigation() {
        assertThat(DiagnosticsNames.operation("openItemForm:PrdSpec")).isEqualTo("Открытие карточки «Спецификация»");
        assertThat(DiagnosticsNames.operation("PrdSpecMtrService.findByParent")).isEqualTo("Чтение строк · Материалы спецификации");
        assertThat(DiagnosticsNames.operation("ui:save-intent:Nomenclature")).isEqualTo("Сохранение «Номенклатура»");
        assertThat(DiagnosticsNames.operation("SomeService.unknown")).isEqualTo("SomeService.unknown");
        assertThat(DiagnosticsNames.operation(null)).isEqualTo("Операция без названия");
        assertThat(DiagnosticsNames.category("PERF_METHOD")).isEqualTo("Измерение");
        assertThat(DiagnosticsNames.level("WARN")).isEqualTo("Предупреждение");
        assertThat(DiagnosticsNames.entity("org.ip.domain.Nomenclature")).isEqualTo("Номенклатура");
        assertThat(DiagnosticsNames.operation("org.ip.service.NomenclatureService.findById")).isEqualTo("Чтение записи · Номенклатура");
        assertThat(DiagnosticsNames.contextLabel("entityId")).isEqualTo("Идентификатор записи");
        assertThat(DiagnosticsNames.contextLabel("futureField")).isEqualTo("futureField");
        assertThat(DiagnosticsNames.denialReason("ATTRIBUTE_PERMISSION_DENIED")).contains("Нет прав на поле", "ATTRIBUTE_PERMISSION_DENIED");
        assertThat(DiagnosticsNames.denialReason("FUTURE_REASON")).isEqualTo("FUTURE_REASON");
    }

    @Test @SuppressWarnings("unchecked")
    void tracePreviewUsesRightSummaryAndClearsItWhenSelectionIsRemoved() {
        UI ui = testUi();
        var panel = new TracePanel(mock(JournalQueryService.class), mock(JournalSearchService.class), null);
        ui.add(panel);
        var master = (org.ipro.filtergrid.jpa.JpaFilterGrid<OperationLogEntity>) ReflectionTestUtils.getField(panel, "master");
        assertThat(master.getGrid().getThemeNames()).contains("compact");
        assertThat(walk(panel).filter(SplitLayout.class::isInstance).map(SplitLayout.class::cast)
                .map(SplitLayout::getOrientation)).containsExactly(SplitLayout.Orientation.HORIZONTAL);
        var row = new OperationLogEntity(); row.setOperation("listPage:Nomenclature"); row.setTraceId(TRACE);
        ReflectionTestUtils.setField(row, "id", 9L);
        master.getGrid().select(row);
        assertThat(button(panel, "Открыть дерево").isVisible()).isTrue();
        assertThat(button(panel, "Копировать Trace ID").isEnabled()).isTrue();
        assertThat(walk(panel).filter(Anchor.class::isInstance).map(Anchor.class::cast).map(Anchor::getText))
                .contains("Скачать TXT", "Скачать JSON");
        assertThat(walk(panel).filter(PayloadTreeView.class::isInstance)).isEmpty();
        master.getGrid().deselectAll();
        assertThat(walk(panel).filter(Button.class::isInstance).map(Button.class::cast)
                .map(Button::getText)).doesNotContain("Открыть дерево");
        assertThat(walk(panel).filter(Anchor.class::isInstance).map(Anchor.class::cast).map(Anchor::getText))
                .doesNotContain("Скачать TXT", "Скачать JSON");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void traceControlsExplainTheServerRejectionAndDisableStart(boolean databaseJournalEnabled) {
        var trace = new TraceServiceImpl(mock(JdbcTemplate.class), () -> NoopEventSink.INSTANCE, databaseJournalEnabled);
        var panel = new TracePanel(mock(JournalQueryService.class), mock(JournalSearchService.class), trace);

        assertThat(button(panel, "Включить трассировку").isEnabled()).isFalse();
        assertThat(walk(panel).filter(ComboBox.class::isInstance).map(ComboBox.class::cast)
                .filter(combo -> "Окно (мин)".equals(combo.getLabel())).findFirst().orElseThrow().isEnabled()).isFalse();
        assertThat(visibleSpans(panel)).anyMatch(text -> text.contains(databaseJournalEnabled
                ? "Приёмник записи событий отключён или работает как заглушка"
                : "Запись в журнал БД выключена (ipro.telemetry.db-journal=false)"));
        assertThat(visibleSpans(panel)).contains("Окно TRACE для system закрыто");
    }

    @Test void traceControlsKeepStopAvailableAndDistinguishTheGlobalWindow() {
        UI ui = testUi();
        var trace = mock(TraceService.class);
        var until = Instant.now().plusSeconds(60);
        var all = new TraceService.TraceWindow(TraceService.ALL_USERS, until);
        when(trace.startAvailability()).thenReturn(StartAvailability.EVENT_SINK_UNAVAILABLE);
        when(trace.activeTraces()).thenReturn(List.of(new TraceService.TraceWindow("system", until), all), List.of(all));
        var search = mock(JournalSearchService.class);
        when(search.search(any(), any())).thenAnswer(call -> org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var panel = new TracePanel(mock(JournalQueryService.class), search, trace);
        ui.add(panel);

        Button stop = button(panel, "Отключить трассировку (system)");
        assertThat(stop.isEnabled()).isTrue();
        stop.click();

        verify(trace).stopTrace("system");
        assertThat(button(panel, "Включить трассировку").isEnabled()).isFalse();
        assertThat(visibleSpans(panel)).contains("Окно TRACE для system закрыто · действует окно для всех пользователей");
    }

    @Test void traceWriterStateUsesTheLocalRunAndDoesNotChangeTheWindowStatus() {
        var previousSecurity = SecurityContextHolder.getContext();
        var previousSink = TelemetryBridge.getSink();
        try {
            var security = SecurityContextHolder.createEmptyContext();
            security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "alice", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(security);
            TelemetryBridge.setSink(NoopEventSink.INSTANCE);

            var local = mock(AsyncEventSink.class);
            when(local.getState()).thenReturn(new AsyncEventSink.SinkState(2, 8, 0, 0, 3, 1, "ошибка JDBC"));
            var identity = new TelemetryRunIdentity("local-test", TelemetryRunIdentity.Kind.DEV, null);
            var journal = new JournalQueryService(mock(JdbcTemplate.class), null, () -> local, identity);
            var trace = mock(TraceService.class);
            when(trace.startAvailability()).thenReturn(StartAvailability.AVAILABLE);
            when(trace.activeTraces()).thenReturn(List.of(new TraceService.TraceWindow("alice", Instant.now().plusSeconds(60))));

            var panel = new TracePanel(journal, mock(JournalSearchService.class), trace);

            assertThat(visibleSpans(panel)).contains("Окно TRACE для alice открыто");
            assertThat(visibleSpans(panel)).anyMatch(text -> text.contains("в этой JVM")
                    && text.contains("экземпляр (instanceId) local-test")
                    && text.contains("запуск (runId) " + identity.origin().runId()));
            assertThat(visibleSpans(panel)).anyMatch(text -> text.contains("В очереди 2")
                    && text.contains("записано событий 8") && text.contains("потеряно 3")
                    && text.contains("сбоев записи 1") && text.contains("Последняя ошибка записи ошибка JDBC"));
        } finally {
            TelemetryBridge.setSink(previousSink);
            SecurityContextHolder.setContext(previousSecurity);
        }
    }

    @Test void registryHealthShowsFailureAndLastPublicationSeparatelyFromWriter() {
        var journal = mock(JournalQueryService.class);
        var time = Instant.parse("2026-11-28T12:00:00Z");
        when(journal.registryHealth()).thenReturn(
                new org.ipro.telemetry.api.RegistryHealth(org.ipro.telemetry.api.RegistryHealth.State.UNAVAILABLE,
                        time, java.time.Duration.ofSeconds(19), "SQLException (08006)"),
                new org.ipro.telemetry.api.RegistryHealth(org.ipro.telemetry.api.RegistryHealth.State.ONLINE,
                        time, java.time.Duration.ZERO, null));
        var panel = new TracePanel(journal, mock(JournalSearchService.class), null);
        assertThat(visibleSpans(panel)).anyMatch(text -> text.contains("ошибка обмена с БД")
                && text.contains("28.11.2026 15:00:00.000 МСК") && text.contains("19 с назад")
                && text.contains("08006"));
        panel.onShow();
        assertThat(visibleSpans(panel)).anyMatch(text -> text.contains("Реестр JVM · связь с БД есть"));
    }

    @Test void traceRetentionShowsLastSuccessfulRunAndFailureSeparately() {
        var journal = mock(JournalQueryService.class);
        var last = Instant.parse("2026-11-28T12:00:00Z");
        when(journal.tracePurgeStatus()).thenReturn(new RetentionPurgeJob.TracePurgeStatus(72, last, 500, null),
                new RetentionPurgeJob.TracePurgeStatus(72, last, 3, "DataAccessException"));
        var panel = new TracePanel(journal, mock(JournalSearchService.class), null);
        assertThat(walk(panel).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText))
                .anyMatch(text -> text.contains("72 ч") && text.contains("удалено за последний проход: 500"));
        panel.onShow();
        assertThat(walk(panel).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText))
                .anyMatch(text -> text.contains("28.11.2026 15:00:00.000 МСК")
                        && text.contains("удалено за последний проход: 3 · сбой последнего прохода: DataAccessException"));
    }

    @Test void traceDownloadChecksTheCurrentServerResultForBothFormats() throws Exception {
        var journal = mock(JournalQueryService.class);
        var panel = new TracePanel(journal, mock(JournalSearchService.class), null);
        for (boolean json : new boolean[]{false, true}) {
            var event = mock(DownloadEvent.class);
            var response = mock(VaadinResponse.class);
            var output = new ByteArrayOutputStream();
            when(event.getResponse()).thenReturn(response);
            when(event.getOutputStream()).thenReturn(output);
            String payload = json ? "{\"text\":\"Трасса\"}" : "Трасса";
            when(journal.exportTrace(7, json)).thenReturn(payload, (String) null);
            var download = panel.downloadTrace(7, json);
            download.handleDownloadRequest(event);
            verify(event).setFileName(json ? "trace-7.json" : "trace-7.txt");
            verify(event).setContentType(json ? "application/json; charset=UTF-8" : "text/plain; charset=UTF-8");
            verify(response).setHeader("Cache-Control", "no-store");
            assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo(payload);

            output.reset();
            download.handleDownloadRequest(event);
            verify(response).setStatus(404);
            verify(event).inline();
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("истёк срок хранения");
        }
        var event = mock(DownloadEvent.class);
        var response = mock(VaadinResponse.class);
        var output = new ByteArrayOutputStream();
        when(event.getResponse()).thenReturn(response);
        when(event.getOutputStream()).thenReturn(output);
        when(journal.exportTrace(7, true)).thenThrow(new org.springframework.security.access.AccessDeniedException("denied"));
        panel.downloadTrace(7, true).handleDownloadRequest(event);
        verify(response).setStatus(403);
        verify(event, never()).setFileName(anyString());
        assertThat(output.toString(StandardCharsets.UTF_8)).contains("права администратора");
    }

    private static PayloadTreeView view(String payload) { return (PayloadTreeView) PayloadTreeView.build(payload); }
    private static UI testUi() {
        UI ui = new UI();
        var session = mock(VaadinSession.class);
        when(session.hasLock()).thenReturn(true);
        when(session.getState()).thenReturn(VaadinSessionState.OPEN);
        when(session.getResourceRegistry()).thenReturn(new com.vaadin.flow.server.StreamResourceRegistry(session));
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class, RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        ui.getInternals().setSession(session);
        VaadinSession.setCurrent(session);
        UI.setCurrent(ui);
        return ui;
    }
    private static Stream<Component> walk(Component component) {
        return Stream.concat(Stream.of(component), component.getChildren().flatMap(DiagnosticsPreviewTest::walk));
    }
    private static List<String> visibleSpans(Component root) {
        return walk(root).filter(Span.class::isInstance).map(Span.class::cast)
                .filter(Span::isVisible).map(Span::getText).toList();
    }
    private static Button button(Component root, String caption) {
        return walk(root).filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.getText().equals(caption)).findFirst().orElseThrow();
    }
    private static Button footerButton(Dialog dialog, String caption) {
        return dialog.getFooter().getElement().getChildren()
                .map(com.vaadin.flow.dom.Element::getComponent).flatMap(java.util.Optional::stream)
                .filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.getText().equals(caption)).findFirst().orElseThrow();
    }

    /** The renderer consumes saved v2 facts; timing calculation is covered in platform-telemetry. */
    static String savedTree(boolean failure) {
        ObjectNode root = node("root", null, "listPage:Nomenclature", 0, 100, 20, 1, 3, 4, 14, failure);
        root.put("schemaVersion", 2).put("operationId", "op-preview").put("traceId", TRACE)
                .put("instanceId", "local").put("runId", "run-preview").put("startedAt", "2026-11-27T08:05:06.123Z");
        ObjectNode a = node("a", "root", "PrdSpecMtrService.findByParent", 10, 80, 20, 1, 4, 3, 11, failure);
        ObjectNode b = node("b", "a", "NomenclatureService.findById", 20, 60, 60, 2, 7, 2, 7, failure);
        b.put("ownSqlMaxMs", 5).put("sqlMaxMs", 5);
        a.put("sqlMaxMs", 5); root.put("sqlMaxMs", 5);
        b.putArray("sql").addObject().put("text", "select id, name from nomenclature where id = ?").put("ms", 5);
        a.putArray("children").add(b); root.putArray("children").add(a);
        return root.toString();
    }

    private static ObjectNode l1Tree() throws Exception {
        var root = (ObjectNode) JSON.readTree(savedTree(false));
        ((ObjectNode) root.at("/children/0/children/0")).remove("sql");
        String template = "v1:" + "a".repeat(64);
        var summary = root.putObject("sqlSummary").put("examplesEnabled", true).put("measuredExecutions", 4)
                .put("executionsWithoutText", 1).put("executionsWithoutTemplateBudget", 1).put("trackedTemplates", 1);
        var slow = summary.putArray("slowSql");
        slow.addObject().put("ordinal", 2).put("spanId", "b").put("ms", 0.125).put("batch", false)
                .put("text", "select item from example where id = ?").put("textTruncated", true).put("templateKey", template);
        slow.addObject().put("ordinal", 3).put("spanId", "root").put("ms", 0.05).put("batch", true);
        summary.putObject("repeatedSql").put("templateKey", template).put("count", 2).put("totalMs", 0.25)
                .put("maxMs", 0.125).put("multipleSpans", true).put("exampleOrdinal", 2);
        return root;
    }
    private static ObjectNode node(String id, String parent, String name, int start, int total, int self,
                                   int ownCount, int ownMs, int sqlCount, int sqlMs, boolean failed) {
        ObjectNode node = JSON.createObjectNode().put("spanId", id).put("name", name)
                .put("startMs", start).put("durationMs", total).put("selfMs", self).put("complete", true)
                .put("ownSqlCount", ownCount).put("ownSqlTotalMs", ownMs).put("ownSqlMaxMs", ownMs)
                .put("sqlCount", sqlCount).put("sqlTotalMs", sqlMs).put("sqlMaxMs", ownMs).put("failed", failed);
        if (parent != null) node.put("parentSpanId", parent);
        return node;
    }
}
