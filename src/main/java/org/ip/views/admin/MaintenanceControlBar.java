package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import java.time.Duration;
import java.time.Instant;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.ipro.telemetry.api.MaintenancePolicyService.AuditUnavailableException;
import org.ipro.telemetry.api.MaintenancePolicyService.OutcomeUnknownException;
import org.ipro.telemetry.api.MaintenancePolicyService.VersionConflictException;
import org.ipro.telemetry.api.RegistryReader;
import org.springframework.security.access.AccessDeniedException;

/** Explicit reads and versioned changes of the shared policy. No polling or registry queries. */
final class MaintenanceControlBar extends HorizontalLayout {
    private final MaintenancePolicyService service;
    private final Duration staleAfter;
    private final Span status = new Span(), reason = new Span(), coverage = new Span(), message = new Span();
    private final Button details = new Button("Подробнее", event -> showDetails());
    private final Button change = new Button("Закрыть вход", event -> openChange());
    private MaintenancePolicy policy;
    private Dialog activeDialog;
    private RegistryReader.Snapshot snapshot;
    private long snapshotNanos;
    private String coverageDetails = "Сведения об экземплярах JVM не загружены.";

    MaintenanceControlBar(MaintenancePolicyService service, Duration staleAfter) {
        this.service = service;
        this.staleAfter = staleAfter;
        addClassName("tl-maintenance");
        setWidthFull(); setPadding(false); setSpacing(false); setAlignItems(Alignment.CENTER);
        status.addClassName("tl-maintenance-status");
        reason.addClassName("tl-maintenance-reason");
        coverage.addClassName("tl-maintenance-coverage");
        message.addClassName("tl-maintenance-message");
        message.getElement().setAttribute("role", "status");
        details.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        change.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
        add(status, reason, coverage, details, change, message);
        setVisible(false);
    }

    void refresh() {
        policy = null;
        message.setText("");
        if (!PresencePanel.isAdmin() || service == null) { setVisible(false); change.setEnabled(false); return; }
        try {
            if (!service.enabled()) { setVisible(false); change.setEnabled(false); return; }
            setVisible(true);
            policy = service.read();
        } catch (AccessDeniedException denied) {
            setVisible(false);
        } catch (RuntimeException unavailable) {
            setVisible(true);
            message.setText("Не удалось прочитать режим входа. Нажмите «Обновить».");
        }
        render();
    }

    void snapshot(RegistryReader.Snapshot value) {
        snapshot(value, System.nanoTime());
    }

    void snapshot(RegistryReader.Snapshot value, long readStartedNanos) {
        snapshot = value;
        snapshotNanos = readStartedNanos;
        updateCoverage();
    }

    private void updateCoverage() {
        if (snapshot == null || snapshot.availability() != RegistryReader.Availability.AVAILABLE
                || snapshot.request().mode() != RegistryReader.Mode.CURRENT) {
            coverage.setText("Поддержка JVM неизвестна");
            coverageDetails = "Нужен успешно загруженный текущий снимок реестра. Данные за период не определяют поддержку всех работающих JVM.";
        } else {
            Instant now = snapshot.readAt().plusNanos(Math.max(0, System.nanoTime() - snapshotNanos));
            var fresh = snapshot.instances().stream().filter(instance -> "UP".equals(instance.state())
                    && instance.heartbeatAt() != null && !instance.heartbeatAt().isAfter(now)
                    && !instance.heartbeatAt().isBefore(now.minus(staleAfter))).toList();
            long supported = fresh.stream().filter(instance -> instance.capabilities().contains(MaintenanceGateSupport.CAPABILITY)).count();
            coverage.setText("Проверка входа · " + supported + " из " + fresh.size() + " JVM");
            coverageDetails = "По снимку " + TelemetryUi.formatTime(snapshot.readAt()) + " МСК. Свежих JVM с проверкой входа — "
                    + supported + ", без поддержки — " + (fresh.size() - supported)
                    + ", без свежей связи — " + (snapshot.instances().size() - fresh.size())
                    + ". Capability сообщает о включённой проверке, без подтверждения конкретной версии политики."
                    + " Отсутствие JVM в снимке не доказывает остановку процесса.";
        }
        coverage.setTitle(coverageDetails);
    }

    private void render() {
        boolean blocked = policy != null && policy.mode() == Mode.LOGIN_BLOCKED;
        status.setText(policy == null ? "Режим входа неизвестен" : blocked ? "Вход закрыт" : "Вход открыт");
        status.getElement().setAttribute("data-mode", policy == null ? "UNKNOWN" : policy.mode().name());
        reason.setText(policy == null ? "" : policy.reason());
        reason.setTitle(policy == null ? "" : policy.reason() + " · " + policy.changedBy() + " · " + TelemetryUi.formatTime(policy.changedAt()) + " МСК");
        change.setText(blocked ? "Открыть вход" : "Закрыть вход");
        change.setEnabled(policy != null && PresencePanel.isAdmin() && isVisible());
        if (blocked) change.removeThemeVariants(ButtonVariant.LUMO_ERROR);
        else change.addThemeVariants(ButtonVariant.LUMO_ERROR);
        message.setVisible(!message.getText().isEmpty());
        updateCoverage();
    }

    private void showDetails() {
        if (!PresencePanel.isAdmin()) { refresh(); return; }
        updateCoverage();
        var dialog = new Dialog();
        dialog.setHeaderTitle("Режим обслуживания"); dialog.setWidth("560px"); dialog.setMaxWidth("95vw");
        var facts = new VerticalLayout(); facts.setPadding(false); facts.setSpacing(false);
        if (policy != null) {
            facts.add(PresenceDetails.fact("Вход", policy.mode() == Mode.OPEN ? "Открыт" : "Закрыт"),
                    PresenceDetails.fact("Причина", policy.reason()), PresenceDetails.fact("Автор", policy.changedBy()),
                    PresenceDetails.fact("Изменено", TelemetryUi.formatTime(policy.changedAt()) + " МСК"));
        } else facts.add(new Span("Текущий режим входа неизвестен."));
        var support = new Span(coverageDetails); support.getStyle().set("overflow-wrap", "anywhere");
        facts.add(support, new Span("Уже работающие сеансы продолжают работу. Закрытый вход не означает готовности БД к изменению схемы."));
        dialog.add(facts); dialog.getFooter().add(new Button("Закрыть", event -> dialog.close()));
        activeDialog = dialog; dialog.open();
    }

    private String coverageWarning() {
        updateCoverage();
        if (snapshot == null || snapshot.availability() != RegistryReader.Availability.AVAILABLE
                || snapshot.request().mode() != RegistryReader.Mode.CURRENT)
            return "Полнота поддержки запрета входа неизвестна.";
        return coverageDetails + " Проверьте поддержку всех принимающих вход экземпляров перед обслуживанием.";
    }

    private void openChange() {
        if (!PresencePanel.isAdmin() || policy == null || !change.isEnabled()) { refresh(); return; }
        activeDialog = new ChangeDialog(policy); activeDialog.open();
    }

    Dialog activeDialog() { return activeDialog; }

    private final class ChangeDialog extends Dialog {
        private final TextArea input = new TextArea("Причина");
        private final Span result = new Span();
        private final Button submit;
        private final MaintenancePolicy expected;
        private final Mode target;
        private boolean attempted;

        ChangeDialog(MaintenancePolicy expected) {
            this.expected = expected;
            target = expected.mode() == Mode.OPEN ? Mode.LOGIN_BLOCKED : Mode.OPEN;
            String action = target == Mode.LOGIN_BLOCKED ? "Закрыть вход" : "Открыть вход";
            setHeaderTitle(action + " во всю систему"); setWidth("520px"); setMaxWidth("95vw");
            input.setWidthFull(); input.setMaxLength(500); input.setRequiredIndicatorVisible(true);
            input.setMinHeight("80px"); input.setMaxHeight("140px");
            result.getElement().setAttribute("role", "status"); result.getStyle().set("overflow-wrap", "anywhere");
            var warning = new Span(target == Mode.LOGIN_BLOCKED
                    ? "Вход будет закрыт на экземплярах с включённой проверкой режима обслуживания. Администраторы смогут войти. Текущие сеансы и начатые сохранения продолжат работу. " + coverageWarning()
                    : "Новые входы обычных пользователей будут разрешены во всех экземплярах этой БД. Убедитесь, что технические работы завершены.");
            var body = new VerticalLayout(warning, input, result); body.setPadding(false); add(body);
            submit = new Button(action, event -> send()); submit.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            if (target == Mode.LOGIN_BLOCKED) submit.addThemeVariants(ButtonVariant.LUMO_ERROR);
            getFooter().add(new Button("Отмена", event -> close()), submit);
        }

        private void send() {
            if (attempted) return;
            if (!PresencePanel.isAdmin()) { result.setText("Нужны права администратора."); submit.setEnabled(false); refresh(); return; }
            String text = input.getValue().strip();
            if (text.isEmpty() || text.length() > 500) { input.setInvalid(true); input.setErrorMessage("Укажите причину от 1 до 500 символов."); return; }
            input.setInvalid(false); attempted = true; input.setReadOnly(true); submit.setEnabled(false);
            try {
                if (!service.enabled()) { result.setText("Управление обслуживанием выключено."); refresh(); return; }
                service.change(expected.version(), target, text);
                refresh(); close();
            } catch (VersionConflictException conflict) {
                refresh(); result.setText("Режим уже изменён другим администратором. Повторно изменение не отправлено. Проверьте текущий режим перед новым действием.");
            } catch (OutcomeUnknownException unknown) {
                refresh(); result.setText("Результат изменения не подтверждён. Повторно команда не отправлена. Проверьте текущее состояние. Код запроса — " + unknown.requestId());
            } catch (AuditUnavailableException audit) {
                refresh(); result.setText("Изменение не выполнено — запись аудита недоступна. Закройте диалог и проверьте состояние.");
            } catch (AccessDeniedException denied) {
                refresh(); result.setText("Недостаточно прав для изменения режима.");
            } catch (RuntimeException failure) {
                refresh(); result.setText("Не удалось подтвердить результат. Проверьте состояние после обновления. Повторно команда не отправлена.");
            }
        }
    }
}
