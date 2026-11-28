package org.ip.views.admin;

import java.time.format.DateTimeFormatter;
import java.util.Locale;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;

import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalQueryService.AggRow;

/**
 * Вкладка «Агрегаты»: сохранённые счётчики perf_stats по окнам.
 */
final class AggregatesPanel extends VerticalLayout {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
            .withZone(TelemetryUi.ZONE);
    private static final Locale RU = Locale.forLanguageTag("ru");

    private final JournalQueryService journal;
    private final Grid<AggRow> aggGrid = new Grid<>(AggRow.class, false);
    private final ComboBox<String> scope = new ComboBox<>("Область");

    AggregatesPanel(JournalQueryService journal) {
        this.journal = journal;
        setSizeFull();
        setPadding(false);
        setSpacing(false);

        scope.setItems("all", "action", "listPage", "service", "sql", "method");
        scope.setItemLabelGenerator(item -> switch (item) {
            case "action" -> "Действия";
            case "listPage" -> "Чтение списков";
            case "service" -> "Сервисы";
            case "sql" -> "SQL";
            case "method" -> "Старые методы";
            default -> "Все";
        });
        scope.setValue("all");
        scope.addValueChangeListener(event -> refresh());

        Button refresh = new Button("Обновить", new Icon(VaadinIcon.REFRESH), e -> refresh());

        HorizontalLayout top = new HorizontalLayout(scope, refresh);
        top.setAlignItems(FlexComponent.Alignment.END);

        aggGrid.addColumn(AggRow::statKey).setHeader("Ключ").setAutoWidth(true);
        aggGrid.addColumn(r -> r.windowStart() == null ? "—" : TIME.format(r.windowStart())).setHeader("Начало окна");
        aggGrid.addColumn(r -> r.windowEnd() == null ? "—" : TIME.format(r.windowEnd())
                + (Boolean.TRUE.equals(r.partialWindow()) ? " (неполное)" : "")).setHeader("Конец окна");
        aggGrid.addColumn(AggRow::count).setHeader("Вызовов");
        aggGrid.addColumn(r -> known(r.slowCount())).setHeader("Медленных");
        aggGrid.addColumn(r -> r.slowCount() == null || r.count() == 0 ? "—"
                : String.format(RU, "%.1f %%", r.slowCount() * 100.0 / r.count())).setHeader("Доля медленных");
        aggGrid.addColumn(r -> known(r.errorCount())).setHeader("Ошибок");
        aggGrid.addColumn(r -> known(r.thresholdMs())).setHeader("Порог, мс");
        aggGrid.addColumn(r -> round1(r.totalMs())).setHeader("Всего, мс");
        aggGrid.addColumn(r -> r.ownTotalMs() == null ? "—" : round1(r.ownTotalMs())).setHeader("Своё, мс");
        aggGrid.addColumn(r -> round1(r.avgMs())).setHeader("Среднее, мс");
        aggGrid.addColumn(r -> round1(r.maxMs())).setHeader("Максимум, мс");
        aggGrid.addColumn(r -> round1(r.p95Ms())).setHeader("P95, мс");

        add(top, aggGrid);
        setFlexGrow(1, aggGrid);

        refresh();
    }

    private void refresh() {
        String value = scope.getValue();
        try {
            aggGrid.setItems(journal.aggregates(
                    "all".equals(value) ? null : value, null, 300));
        } catch (RuntimeException e) {
            aggGrid.setItems(java.util.List.of());
            com.vaadin.flow.component.notification.Notification.show(
                    "Ошибка загрузки агрегатов: " + e.getMessage(), 5000,
                    com.vaadin.flow.component.notification.Notification.Position.MIDDLE);
        }
    }

    private static String round1(double value) {
        return String.valueOf(Math.round(value * 10.0) / 10.0);
    }

    private static String known(Long value) {
        return value == null ? "—" : value.toString();
    }
}
