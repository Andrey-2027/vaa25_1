package org.ip.views.admin;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import com.vaadin.flow.component.UI;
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
        openPayloadDialog(journal.payloadById(id), id);
    }

    static void openPayloadDialog(String payload, long id) {
        new OperationDetailsView(payload, id).open();
    }
}
