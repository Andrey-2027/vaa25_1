package org.ip.views.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceWaterfallViewTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void oneScalePlaces1008060CallsAndKeepsSqlOffTheTimeline() {
        var view = view(DiagnosticsPreviewTest.savedTree(false));
        assertThat(view.isWaterfall()).isTrue();
        assertThat(view.tree().getColumns().stream().filter(column -> column.isVisible()).map(column -> column.getKey()))
                .containsExactly("node", "timeline", "total");
        var a = view.root().children().getFirst(); var b = a.children().getFirst();
        assertBar(view, view.root(), "0.0%", "100.0%");
        assertBar(view, a, "10.0%", "80.0%");
        assertBar(view, b, "20.0%", "60.0%");
        var rootTrack = view.timelineCell(view.root()).getElement();
        assertThat(rootTrack.getChildCount()).isEqualTo(3);
        assertThat(rootTrack.getChild(1).getClassList()).contains("tl-time-gap");
        assertThat(rootTrack.getChild(1).getStyle().get("width")).isEqualTo("10.0%");
        assertThat(rootTrack.getChild(2).getStyle().get("left")).isEqualTo("90.0%");
        var sql = b.children().getFirst().children().getFirst();
        assertThat(view.timelineCell(sql).getText()).isEqualTo("Начало SQL не записано");
        assertThat(view.timelineNotice().getText()).contains("На шкале показаны сервисные вызовы");
        assertThat(view.detail().getValue()).contains("Окончание от старта операции: 100 мс");
    }

    @Test void switchingModesKeepsExpandedBranchesSelectionAndFullSqlText() {
        var view = view(DiagnosticsPreviewTest.savedTree(false));
        var a = view.root().children().getFirst(); var b = a.children().getFirst();
        var group = b.children().getFirst(); var sql = group.children().getFirst();
        view.tree().expand(a, b, group); view.tree().select(sql);
        var selectedDetail = view.detail().getValue();
        view.treeModeButton().click();
        assertThat(view.isWaterfall()).isFalse();
        assertThat(view.tree().getColumnByKey("self").isVisible()).isTrue();
        assertThat(view.tree().getColumnByKey("sqlTime").isVisible()).isTrue();
        view.waterfallModeButton().click();
        assertThat(view.isWaterfall()).isTrue();
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(sql);
        assertThat(view.detail().getValue()).isEqualTo(selectedDetail);
        assertThat(view.tree().isExpanded(a)).isTrue();
        assertThat(view.tree().isExpanded(b)).isTrue();
        assertThat(view.tree().isExpanded(group)).isTrue();
        assertThat(view.waterfallModeButton().getElement().getAttribute("aria-pressed")).isEqualTo("true");
    }

    @Test void legacyAndFutureDataKeepNumericalTreeWithoutFabricatingTiming() {
        for (String payload : new String[] { "{\"name\":\"old\",\"durationMs\":100}",
                "{\"schemaVersion\":99,\"name\":\"future\",\"durationMs\":100}" }) {
            var view = view(payload);
            assertThat(view.isWaterfall()).isFalse();
            assertThat(view.waterfallModeButton().isEnabled()).isFalse();
            assertThat(view.tree().getColumnByKey("timeline").isVisible()).isFalse();
            assertThat(view.root().totalMs()).isEqualTo(100);
            assertThat(view.timelineNotice().getText()).contains("Водопад недоступен");
            assertThat(view.root().detail()).doesNotContain("Некорректные границы");
        }
    }

    @Test void switchingModesKeepsRawJsonAndReturnsToTheSameExecution() {
        String payload = groupedPayload();
        var view = view(payload);
        var group = view.root().children().getFirst();
        var execution = group.children().get(1);
        view.tree().expand(group);
        view.tree().select(execution);
        var executionDetail = view.detail().getValue();
        assertThat(executionDetail).contains("Исполнение: two");
        view.rawButton().click();

        view.treeModeButton().click();
        assertThat(view.treeModeButton().getElement().getAttribute("aria-pressed")).isEqualTo("true");
        assertThat(view.timelineNotice().isVisible()).isFalse();
        assertThat(view.detail().getValue()).isEqualTo(payload);
        view.waterfallModeButton().click();
        assertThat(view.timelineNotice().isVisible()).isTrue();
        assertThat(view.timelineNotice().getText()).contains("Штриховка");
        assertThat(view.detail().getValue()).isEqualTo(payload);
        assertThat(view.tree().isExpanded(group)).isTrue();
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(execution);

        view.rawButton().click();
        assertThat(view.detail().getValue()).isEqualTo(executionDetail);
    }

    @Test void waterfallUsesCallOrderAndRestoresNumericalTreeSorting() {
        var view = view(DiagnosticsPreviewTest.savedTree(false));
        var a = view.root().children().getFirst(); view.tree().expand(a); view.tree().select(a);
        view.treeModeButton().click();
        var sort = new com.vaadin.flow.component.grid.GridSortOrder<>(view.tree().getColumnByKey("node"),
                com.vaadin.flow.data.provider.SortDirection.DESCENDING);
        view.tree().sort(java.util.List.of(sort));
        view.waterfallModeButton().click();
        assertThat(view.tree().getSortOrder()).isEmpty();
        assertThat(view.tree().isExpanded(a)).isTrue();
        view.treeModeButton().click();
        assertThat(view.tree().getSortOrder()).containsExactly(sort);
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(a);
    }

    @Test void zeroDurationHasVisibleMarkerWithoutDivisionByZero() throws Exception {
        ObjectNode payload = (ObjectNode) JSON.readTree(DiagnosticsPreviewTest.savedTree(false));
        payload.put("durationMs", 0).put("selfMs", 0); payload.remove("children");
        var view = view(payload.toString());
        assertThat(view.isWaterfall()).isTrue();
        assertBar(view, view.root(), "0.0%", "0.0%");
        assertThat(view.timelineNotice().getText()).contains("0 мс");
    }

    @Test void malformedChildDoesNotGetClippedIntoAConvincingBar() throws Exception {
        ObjectNode payload = (ObjectNode) JSON.readTree(DiagnosticsPreviewTest.savedTree(false));
        ((ObjectNode) payload.path("children").get(0)).put("startMs", 90);
        var view = view(payload.toString());
        assertThat(view.isWaterfall()).isTrue();
        var a = view.root().children().getFirst();
        assertThat(view.timelineCell(a).getText()).isEqualTo("Интервал неизвестен");
        assertThat(view.timelineNotice().getText()).contains("выходит за границы родителя");
        assertThat(a.totalMs()).isEqualTo(80);
        view.treeModeButton().click();
        assertThat(view.timelineNotice().isVisible()).isTrue();
        assertThat(view.timelineNotice().getText()).contains("выходит за границы родителя").doesNotContain("Штриховка");
    }

    @Test void modeSwitchWhileDetailsExpandedKeepsSplitterAndSelectedCall() {
        var view = view(DiagnosticsPreviewTest.savedTree(false));
        var a = view.root().children().getFirst(); view.tree().select(a);
        view.split().setSplitterPosition(63);
        var expand = view.expandButton();
        assertThat(expand.getElement().getAttribute("aria-expanded")).isEqualTo("false");
        expand.click();
        assertThat(expand.getText()).isEqualTo("Вернуть водопад");
        assertThat(expand.getElement().getAttribute("aria-expanded")).isEqualTo("true");
        view.treeModeButton().click();
        assertThat(expand.getText()).isEqualTo("Вернуть дерево");
        view.waterfallModeButton().click();
        assertThat(expand.getText()).isEqualTo("Вернуть водопад");
        assertThat(view.split().getPrimaryComponent().isVisible()).isFalse();
        expand.click();
        assertThat(expand.getText()).isEqualTo("Развернуть подробности");
        assertThat(expand.getElement().getAttribute("aria-expanded")).isEqualTo("false");
        assertThat(view.split().getSplitterPosition()).isEqualTo(63);
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(a);
        assertThat(view.detail().getValue()).contains("Окончание от старта операции: 90 мс");
    }

    @Test void failedCallsKeepTextAndColorMarkersInBothViews() {
        var view = view(DiagnosticsPreviewTest.savedTree(true));
        var selected = view.tree().asSingleSelect().getValue();
        assertThat(selected.label()).startsWith("Ошибка:");
        var bar = view.timelineCell(selected).getElement().getChild(0);
        assertThat(bar.getClassList()).contains("tl-time-failed");
        view.treeModeButton().click();
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(selected);
        assertThat(view.tree().getPartNameGenerator().apply(selected)).isEqualTo("tl-row-error");
    }

    private static void assertBar(PayloadTreeView view, PayloadTreeView.PayloadNode row, String left, String width) {
        var bar = view.timelineCell(row).getElement().getChild(0);
        assertThat(bar.getStyle().get("left")).isEqualTo(left);
        assertThat(bar.getStyle().get("width")).isEqualTo(width);
    }
    @Test void savedJdbcIntervalAndPartialCaptureAreExplainedOnTheCommonScale() throws Exception {
        var json = (ObjectNode) JSON.readTree(DiagnosticsPreviewTest.savedTree(false));
        var sql = (ObjectNode) json.path("children").get(0).path("children").get(0).path("sql").get(0);
        sql.put("startMs", 25).put("endMs", 30).put("executionId", "sql-1").put("batch", true).put("textTruncated", true);
        json.putObject("sqlCapture").put("capturedExecutions", 1).put("capturedIntervals", 1)
                .put("capturedTexts", 1).put("truncatedTexts", 1).put("droppedExecutions", 3)
                .put("payloadTruncated", false).put("maxPayloadBytes", 1048576);
        var view = view(json.toString());
        var row = view.root().children().getFirst().children().getFirst().children().getFirst();
        view.tree().select(row);
        assertThat(view.detail().getValue()).contains("Начало от старта операции: 25 мс", "Окончание: 30 мс",
                "один вызов executeBatch", "Текст SQL сокращён");
        assertBar(view, row, "25.0%", "5.0%");
        assertThat(view.timelineCell(row).getElement().getChild(0).getClassList()).contains("tl-time-sql");
        assertThat(view.getChildren().filter(com.vaadin.flow.component.html.Span.class::isInstance)
                .map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText))
                .anyMatch(text -> text.contains("пропущено подробностей 3"));
    }

    @Test void showsSeparateGroupSegmentsAndKeepsExecutionsSelectableInEitherMode() {
        var view = view(groupedPayload());
        var root = view.root();
        var group = root.children().getFirst();
        var ungrouped = root.children().get(1);
        var service = root.children().getLast();
        assertThat(group.label()).startsWith("SQL ×3");
        assertThat(view.tree().getTreeData().getChildren(group)).hasSize(3);
        assertThat(ungrouped.label()).contains("Текст SQL не записан");
        assertThat(service.interval().startMs()).isEqualTo(80);

        var track = view.timelineCell(group).getElement();
        assertThat(track.getChildCount()).isEqualTo(3);
        assertThat(track.getChild(0).getStyle().get("left")).isEqualTo("5.0%");
        assertThat(track.getChild(0).getStyle().get("width")).isEqualTo("1.5%");
        assertThat(track.getChild(1).getStyle().get("left")).isEqualTo("20.0%");
        assertThat(track.getChild(1).getStyle().get("width")).isEqualTo("2.0%");
        assertThat(track.getChild(2).getStyle().get("left")).isEqualTo("75.0%");
        assertThat(track.getChild(2).getStyle().get("width")).isEqualTo("13.0%");

        view.tree().select(group);
        assertThat(view.detail().getValue()).contains("Сохранено исполнений: 3", "Сумма JDBC: 33 мс",
                "Максимум JDBC: 26 мс", "Диапазон: 166 мс", "относятся к сохранённым исполнениям");
        var execution = group.children().getFirst();
        view.tree().expand(group);
        view.tree().select(execution);
        view.treeModeButton().click();
        view.waterfallModeButton().click();
        assertThat(view.tree().isExpanded(group)).isTrue();
        assertThat(view.tree().asSingleSelect().getValue()).isSameAs(execution);
        assertThat(view.detail().getValue()).contains("Исполнение: one", "select id from t where id = ?");
        assertThat(root.detail()).contains("Не покрыто вложенными замерами", "0 — 10 мс", "176 — 200 мс");
        assertThat(view.getChildren().filter(com.vaadin.flow.component.html.Span.class::isInstance)
                .map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText))
                .anyMatch(text -> text.contains("JDBC операции · измерено 5 · сохранено 4 · с интервалом 4 · с текстом 3"
                        + " · пропущено подробностей 1"));
    }

    @Test void sqlIntersectingAChildKeepsNumbersAndCoverageWithoutAnInventedPosition() throws Exception {
        ObjectNode payload = (ObjectNode) JSON.readTree(groupedPayload());
        ((ObjectNode) payload.path("sql").get(0)).put("startMs", 75).put("endMs", 83).put("ms", 8);
        var view = view(payload.toString());
        var root = view.root();
        assertThat(root.detail()).contains("с интервалом 4 · на шкале 0", "Собственный JDBC пересекает дочерний вызов")
                .doesNotContain("Не покрыто вложенными замерами");
        var group = root.children().stream().filter(row -> row.label().startsWith("SQL ×3")).findFirst().orElseThrow();
        assertThat(group.detail()).contains("Сохранено исполнений: 3", "Диапазон: — мс");
        assertThat(group.segments()).isEmpty();
        assertThat(view.timelineCell(group).getText()).isEqualTo("Положение SQL недостоверно");
        assertThat(view.timelineCell(group.children().getFirst()).getText()).isEqualTo("Положение SQL недостоверно");
    }

    static String groupedPayload() {
        String key = "v1:" + "a".repeat(64);
        return """
                {"schemaVersion":2,"operationId":"op","instanceId":"local","runId":"run","startedAt":"2026-11-27T08:05:06Z",
                 "name":"Service.load","spanId":"root","startMs":0,"durationMs":200,"selfMs":160,"complete":true,
                 "ownSqlCount":5,"ownSqlTotalMs":40,"ownSqlMaxMs":26,"sqlCount":5,"sqlTotalMs":40,"sqlMaxMs":26,
                 "sql":[
                   {"text":"select id from t where id = ?","templateKey":"%s","executionId":"one","startMs":10,"endMs":13,"ms":3},
                   {"text":"select id from t where id = ?","templateKey":"%s","executionId":"two","startMs":40,"endMs":44,"ms":4},
                   {"text":"select id from t where id = ?","templateKey":"%s","executionId":"three","startMs":150,"endMs":176,"ms":26},
                   {"executionId":"unknown","startMs":60,"endMs":62,"ms":2}
                 ],"children":[{"name":"Service.child","spanId":"child","parentSpanId":"root","startMs":80,"durationMs":40,"selfMs":40,
                   "ownSqlCount":0,"ownSqlTotalMs":0,"ownSqlMaxMs":0,"sqlCount":0,"sqlTotalMs":0,"sqlMaxMs":0,"complete":true}]}
                """.formatted(key, key, key);
    }
    private static PayloadTreeView view(String payload) { return (PayloadTreeView) PayloadTreeView.build(payload); }
}
