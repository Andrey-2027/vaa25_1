package org.ip.views.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.VaadinSessionState;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.ipro.telemetry.model.OperationLogEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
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

    @Test void journalDetailsPreserveSelectedRowFilterAndSortWhenDialogCloses() {
        UI ui = new UI();
        var session = mock(VaadinSession.class);
        when(session.hasLock()).thenReturn(true);
        when(session.getState()).thenReturn(VaadinSessionState.OPEN);
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class, RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        ui.getInternals().setSession(session);
        VaadinSession.setCurrent(session); UI.setCurrent(ui);
        var journal = mock(JournalQueryService.class);
        when(journal.payloadById(7)).thenReturn(savedTree(false));
        var search = mock(JournalSearchService.class);
        when(search.search(any(), any())).thenAnswer(call -> org.springframework.data.domain.Page.empty(call.getArgument(1)));
        var panel = new JournalPanel(journal, search);
        ui.add(panel);
        Button details = button(panel, "Подробности");
        Button copy = button(panel, "Копировать Trace ID");
        assertThat(details.isEnabled()).isFalse();
        assertThat(copy.isEnabled()).isFalse();
        OperationLogEntity row = new OperationLogEntity();
        ReflectionTestUtils.setField(row, "id", 7L); row.setTraceId(TRACE);
        panel.showTrace(TRACE); panel.grid().select(row);
        var sort = panel.grid().getSortOrder();
        assertThat(copy.isEnabled()).isTrue();
        details.click();
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        Dialog dialog = walk(ui).filter(Dialog.class::isInstance).map(Dialog.class::cast).findFirst().orElseThrow();
        assertThat(dialog.isOpened()).isTrue();
        assertThat(walk(dialog).filter(PayloadTreeView.class::isInstance)).hasSize(1);
        footerButton(dialog, "На весь экран").click();
        assertThat(dialog.getHeight()).isEqualTo("calc(100dvh - 24px)");
        footerButton(dialog, "Закрыть").click();
        assertThat(dialog.isOpened()).isFalse();
        assertThat(panel.grid().asSingleSelect().getValue()).isSameAs(row);
        assertThat(panel.grid().getSortOrder()).isEqualTo(sort);
        var filter = (org.ipro.filtergrid.TextFilter<?>) ReflectionTestUtils.getField(panel, "traceIdFilter");
        assertThat(filter.getTextField().getValue()).isEqualTo(TRACE);
        assertThat(panel.grid().getColumnByKey("startedAt")).isNotNull();
        assertThat(panel.grid().getColumnByKey("time")).isNull();
        verify(journal).payloadById(7);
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
    }

    @Test @SuppressWarnings("unchecked")
    void tracePreviewUsesRightSummaryAndClearsItWhenSelectionIsRemoved() {
        var panel = new TracePanel(mock(JournalQueryService.class), mock(JournalSearchService.class), null);
        var master = (org.ipro.filtergrid.jpa.JpaFilterGrid<OperationLogEntity>) ReflectionTestUtils.getField(panel, "master");
        assertThat(master.getGrid().getThemeNames()).contains("compact");
        assertThat(walk(panel).filter(SplitLayout.class::isInstance).map(SplitLayout.class::cast)
                .map(SplitLayout::getOrientation)).containsExactly(SplitLayout.Orientation.HORIZONTAL);
        var row = new OperationLogEntity(); row.setOperation("listPage:Nomenclature"); row.setTraceId(TRACE);
        ReflectionTestUtils.setField(row, "id", 9L);
        master.getGrid().select(row);
        assertThat(button(panel, "Открыть дерево").isVisible()).isTrue();
        assertThat(button(panel, "Копировать Trace ID").isEnabled()).isTrue();
        assertThat(walk(panel).filter(PayloadTreeView.class::isInstance)).isEmpty();
        master.getGrid().deselectAll();
        assertThat(walk(panel).filter(Button.class::isInstance).map(Button.class::cast)
                .map(Button::getText)).doesNotContain("Открыть дерево");
    }

    private static PayloadTreeView view(String payload) { return (PayloadTreeView) PayloadTreeView.build(payload); }
    private static Stream<Component> walk(Component component) {
        return Stream.concat(Stream.of(component), component.getChildren().flatMap(DiagnosticsPreviewTest::walk));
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
