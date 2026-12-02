package org.ipro.form.coordinator;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Pre;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.textfield.TextArea;
import org.ipro.metadata.MetadataResolver;
import org.ipro.rls.RlsAccessDeniedException;
import org.ipro.rls.c5.C5AccessDeniedException;
import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.core.MdcKeys;
import org.ipro.telemetry.core.SecurityEventLogger;
import org.ipro.telemetry.core.TelemetryBridge;
import org.ipro.vaadin.telemetry.TelemetryErrorHandler;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;

/** Internal UI adapter. Never interprets exception text as permission data. */
public final class AccessDenialPresentation {
    private static final String COPY_MESSAGE_JS = """
        if (!window.isSecureContext || !navigator.clipboard || !navigator.clipboard.writeText) {
          return false;
        }
        try {
          await navigator.clipboard.writeText($0);
          return true;
        } catch (refused) {
          return false;
        }
        """;

    private AccessDenialPresentation() { }

    /** Safe text and server-only administrative details (empty for other subjects). */
    public record Report(String message, String administrativeDetails) { }

    public static AccessDeniedException find(Throwable error) {
        return AccessDenial.find(error);
    }

    public static boolean allowsDetails() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated()
            && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
    }

    public static Report describe(Throwable error, String action, MetadataResolver metadataResolver) {
        var denied = find(error);
        if (denied == null) {
            throw new IllegalArgumentException("Expected an access denial");
        }
        String explanation = "Недостаточно прав для этого действия.";
        if (denied instanceof C5AccessDeniedException c5 && c5.decision() != null) {
            var decision = c5.decision();
            explanation = switch (decision.operation()) {
                case READ -> "Нет права чтения";
                case CREATE -> "Нет права создания";
                case UPDATE -> "Нет права изменения";
                case DELETE -> "Нет права удаления";
                case EXECUTE -> "Нет права выполнения действия";
            };
            String label = label(c5.entityType(), metadataResolver);
            explanation += label.isEmpty() ? "." : ": «" + label + "».";
            if (decision.reason() == org.ipro.rls.c5.C5DecisionReason.UNAUTHENTICATED) {
                explanation = "Для этого действия необходимо войти в систему.";
            }
        } else if (denied instanceof RlsAccessDeniedException) {
            explanation = "Действие запрещено ограничениями доступа к данным.";
        }
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        String user = authentication == null ? "не определён" : authentication.getName();
        String traceId = MDC.get(MdcKeys.TRACE_ID);
        AccessDenial report;
        try (var sessionScope = SessionKeys.bind(TelemetryErrorHandler.currentSessionKey())) {
            report = new SecurityEventLogger(TelemetryBridge.getSink()).recordDenial(denied, action, user, traceId);
        }
        String details = "Код диагностики: " + report.reference() + "\nДействие: " + action
            + "\nПричина: " + report.reason() + "\nОперация: " + java.util.Objects.toString(report.operation(), "")
            + "\nКлюч проверки: " + java.util.Objects.toString(report.key(), "")
            + "\nСущность: " + java.util.Objects.toString(report.entity(), "не определена")
            + "\nПользователь: " + user
            + "\nTrace ID: " + (traceId == null ? "не создан" : traceId);
        return new Report(action + ". " + explanation
            + " Обратитесь к администратору. Код диагностики: " + report.reference(),
            allowsDetails() ? details : "");
    }

    private static String label(Class<?> type, MetadataResolver resolver) {
        if (type == null || resolver == null) {
            return "";
        }
        try {
            // Only declared metadata is used; never query a denied entity for its name.
            return resolver.resolve(type).getListFormTitle();
        } catch (RuntimeException unknownMetadata) {
            LoggerFactory.getLogger(AccessDenialPresentation.class)
                .warn("Cannot resolve metadata label for denied type " + type.getName(), unknownMetadata);
            return "";
        }
    }

    public static Details details(String administrativeDetails) {
        if (!allowsDetails() || administrativeDetails == null || administrativeDetails.isEmpty()) {
            return null;
        }
        Pre text = new Pre();
        text.setText(administrativeDetails);
        text.getStyle().set("white-space", "pre-wrap");
        return new Details("Подробнее (для администратора)", text);
    }

    public static void show(Report report) {
        Dialog dialog = new Dialog();
        dialog.setHeaderTitle("Доступ запрещён");
        dialog.add(new Paragraph(report.message()));
        var details = details(report.administrativeDetails());
        if (details != null) {
            dialog.add(details);
        }
        dialog.getFooter().add(copyMessageButton(report.message()),
            new Button("Закрыть", event -> dialog.close()));
        dialog.setMaxWidth("700px");
        dialog.open();
    }

    /** Copies the visible message with the diagnostic reference. */
    public static Button copyMessageButton(String message) {
        java.util.Objects.requireNonNull(message, "message");
        return new Button("Скопировать сообщение", event -> {
            UI ui = event.getSource().getUI().orElseThrow();
            ui.getPage().executeJs(COPY_MESSAGE_JS, message).then(Boolean.class, copied -> {
                if (Boolean.TRUE.equals(copied)) {
                    Notification.show("Сообщение скопировано", 2000, Notification.Position.BOTTOM_START);
                } else {
                    showMessageForManualCopy(message);
                }
            });
        });
    }

    private static void showMessageForManualCopy(String message) {
        TextArea field = new TextArea("Сообщение");
        field.setValue(message);
        field.setReadOnly(true);
        field.setWidthFull();
        field.setAutoselect(true);
        Dialog dialog = new Dialog();
        dialog.setHeaderTitle("Скопировать сообщение");
        dialog.add(new Paragraph("Браузер не разрешил автоматическое копирование. "
            + "Выделите сообщение и скопируйте его вручную."), field);
        dialog.getFooter().add(new Button("Закрыть", event -> dialog.close()));
        dialog.setWidth("600px");
        dialog.setMaxWidth("100%");
        dialog.open();
        field.focus();
    }
}
