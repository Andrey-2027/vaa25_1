package org.ip.views.admin;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.notification.Notification;
import org.ipro.telemetry.core.JournalQueryService;

/** Общие хелперы UI диагностики: время, цвета уровней, диалог payload. */
final class TelemetryUi {

    static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss.SSS");
    static final ZoneId ZONE = ZoneId.of("Europe/Moscow");

    private TelemetryUi() {
    }

    static String formatTime(Instant instant) {
        return instant == null ? "" : TIME.format(instant.atZone(ZONE));
    }

    static void copyText(String text) {
        if (text == null || text.isBlank() || UI.getCurrent() == null) return;
        UI.getCurrent().getPage().executeJs(
                "return navigator.clipboard?.writeText ? navigator.clipboard.writeText($0).then(() => true, () => false) : false", text)
                .then(Boolean.class, copied -> Notification.show(Boolean.TRUE.equals(copied)
                        ? "Скопировано" : "Копирование недоступно. Текст можно выделить в подробностях."));
    }

    /** CSS-класс уровня журнала для цветовой разметки (см. telemetry-grid.css). */
    static String levelClass(String level) {
        if (level == null) {
            return "tl-level-info";
        }
        return switch (level.toUpperCase()) {
            case "ERROR" -> "tl-level-error";
            case "WARN" -> "tl-level-warn";
            default -> "tl-level-info";
        };
    }

    /** Короткий traceId для показа в гриде. */
    static String shortTrace(String traceId) {
        return traceId != null && traceId.length() > 12
                ? traceId.substring(0, 12) + "…"
                : traceId;
    }

    /** Полный traceId без сокращения (для тултипов). */
    static String fullTrace(String traceId) {
        return traceId == null ? "" : traceId;
    }

    /** Диалог с деревом операции (переиспользует PayloadTreeView журнала). */
    static void openPayloadDialog(JournalQueryService journal, long id) {
        String payload = journal.payloadById(id);
        Dialog dialog = new Dialog();
        dialog.setHeaderTitle("Подробности операции · №" + id);
        dialog.setWidth("1200px");
        dialog.setMaxWidth("calc(100vw - 24px)");
        dialog.setHeight("min(760px, calc(100dvh - 24px))");
        dialog.setCloseOnEsc(true);
        dialog.setCloseOnOutsideClick(false);
        dialog.addClassName("tl-operation-dialog");
        dialog.add(PayloadTreeView.build(payload));
        Button maximize = new Button("На весь экран", event -> {
            boolean full = dialog.getElement().getClassList().contains("tl-fullscreen");
            dialog.getElement().getClassList().set("tl-fullscreen", !full);
            dialog.setWidth(full ? "1200px" : "calc(100vw - 24px)");
            dialog.setHeight(full ? "min(760px, calc(100dvh - 24px))" : "calc(100dvh - 24px)");
            ((Button) event.getSource()).setText(full ? "На весь экран" : "Обычный размер");
        });
        dialog.getFooter().add(maximize, new Button("Закрыть", event -> dialog.close()));
        dialog.open();
    }
}
