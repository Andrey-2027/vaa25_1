package org.ip.views.admin;

import com.vaadin.flow.component.ClientCallable;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.ipro.telemetry.api.RegistryOperations;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.springframework.security.access.AccessDeniedException;

/** A stable request ID and frozen reason survive an uncertain send and reopening this dialog. */
final class SessionTerminationDialog extends Dialog {
    private final SessionTerminationService service;
    private final Target target;
    private final SessionTerminationPanel.Request state;
    private final BooleanSupplier current;
    private final Runnable check, refresh;
    private final TextArea reason = new TextArea("Причина");
    private final Checkbox confirmSelf = new Checkbox("Подтверждаю завершение своего текущего входа");
    private final Span message = new Span();
    private final VerticalLayout facts = new VerticalLayout();
    private final Button submit = new Button("Завершить сеанс", event -> send());
    private final Button inspect = new Button("Проверить результат", event -> refreshStatus());
    SessionTerminationDialog(SessionTerminationService service, Target target, RegistryReader.Session session,
                             RegistryReader.Instance owner, SessionTerminationPanel.Request state,
                             BooleanSupplier current, Runnable check, Runnable refresh) {
        this.service = service; this.target = target; this.state = state; this.current = current; this.check = check; this.refresh = refresh;
        setHeaderTitle("Завершение сеанса · " + target.userId()); setWidth("520px"); setMaxWidth("95vw");
        var identity = PresenceDetails.fact("Адресат", target.userId() + " · " + (owner == null || owner.computer() == null ? "JVM неизвестна" : owner.computer())
                + (session.loginAt() == null ? " · время входа неизвестно" : " · вход " + TelemetryUi.formatTime(session.loginAt()) + " МСК"));
        reason.setWidthFull(); reason.setMaxLength(500); reason.setRequiredIndicatorVisible(true);
        reason.setMinHeight("70px"); reason.setMaxHeight("120px"); reason.setValue(state.reason);
        reason.setValueChangeMode(com.vaadin.flow.data.value.ValueChangeMode.EAGER);
        facts.setPadding(false); facts.setSpacing(false); facts.setWidthFull();
        message.setWidthFull(); message.getStyle().set("overflow-wrap", "anywhere"); message.getElement().setAttribute("role", "status");
        var warning = new Span("Новые запросы этого входа будут запрещены. Несохранённые данные формы могут быть потеряны. Уже начатое сохранение сможет завершиться.");
        warning.addClassName("tl-presence-hint");
        var body = new VerticalLayout(identity, warning, reason, confirmSelf, facts, message);
        body.setPadding(false); body.setSpacing(false); body.getStyle().set("gap", "var(--lumo-space-s)"); add(body);
        submit.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_SMALL);
        inspect.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        var close = new Button("Закрыть", event -> close()); close.addThemeVariants(ButtonVariant.LUMO_SMALL);
        getFooter().add(inspect, submit, close);
        confirmSelf.addValueChangeListener(event -> update());
        addOpenedChangeListener(event -> { if (event.isOpened() && state.attempted) refreshStatus(); });
        addAttachListener(event -> getElement().executeJs("""
                if(this.__terminationDialogTimer)return;
                const tick=()=>{if(!this.isConnected){delete this.__terminationDialogTimer;return;}
                  if(this.opened&&!document.hidden)this.$server.refreshTerminationDialog();
                  this.__terminationDialogTimer=setTimeout(tick,5000);};
                this.__terminationDialogTimer=setTimeout(tick,5000);
                """));
        update();
    }
    private static UUID ownKey() {
        UUID key = SessionKeys.current(); if (key != null) return key;
        try { var session = com.vaadin.flow.server.VaadinSession.getCurrent(); return session == null || session.getSession() == null ? null : SessionKeys.read(session.getSession()::getAttribute); }
        catch (IllegalStateException closed) { return null; }
    }
    private boolean requiresSelfConfirmation() { UUID key = ownKey(); return key == null || target.sessionKey().equals(key); }
    private boolean serviceEnabled() { try { return service.enabled(); } catch (RuntimeException error) { return false; } }
    void selectionChanged() { update(); }
    private void update() {
        boolean self = requiresSelfConfirmation(); confirmSelf.setVisible(self); confirmSelf.setEnabled(!state.attempted || state.retry);
        reason.setReadOnly(state.attempted);
        if (state.inspection != null) reason.setValue(state.inspection.command().reason());
        boolean permitted = PresencePanel.isAdmin() && serviceEnabled();
        submit.setText(state.attempted ? "Повторить отправку" : "Завершить сеанс");
        submit.setVisible(!state.attempted || state.retry);
        submit.setEnabled(permitted && current.getAsBoolean() && (!state.attempted || state.retry) && (!self || confirmSelf.getValue()));
        inspect.setVisible(state.attempted); inspect.setEnabled(permitted && state.attempted);
        facts.removeAll(); facts.add(PresenceDetails.fact("Команда", SessionTerminationPanel.commandText(state)));
        String physical = state.inspection == null ? "Пока не проверено" : state.inspection.session() == null
                ? "Нет записи в реестре; физическое закрытие не подтверждено" : switch (state.inspection.session().state()) {
                    case "ENDED" -> "Завершён (подтверждено реестром)";
                    case "CLOSING", "REVOKED" -> "Закрывается; новые запросы запрещены";
                    default -> "Открыт по последним сведениям реестра";
                };
        facts.add(PresenceDetails.fact("Сеанс", physical));
        var command = SessionTerminationPanel.command(state);
        if (command != null) {
            facts.add(PresenceDetails.fact("Автор", command.requestedBy()));
            facts.add(PresenceDetails.fact("Срок до первого применения", TelemetryUi.formatTime(command.expiresAt()) + " МСК"));
        }
        if (SessionTerminationPanel.auditPending(state)) facts.add(PresenceDetails.fact("Аудит", "Результат не подтверждён в SECURITY-журнале. Состояние команды и отзыв сохраняются."));
        if (state.inspection != null) {
            facts.add(PresenceDetails.fact("Проверено", TelemetryUi.formatTime(state.inspection.readAt()) + " МСК"));
            if (state.inspection.session() != null) {
                var closure = RegistryOperations.readClosure(state.inspection.session().operationDetails());
                if (closure != null && closure.delayed() && !"ENDED".equals(state.inspection.session().state()))
                    facts.add(PresenceDetails.fact("Закрытие", "Завершение задерживается; ожидается ранее допущенная работа или освобождение блокировки"));
            }
        }
        var ids = new LinkedHashMap<String,String>(); ids.put("Ключ сеанса", target.sessionKey().toString()); ids.put("Запуск JVM", target.runId().toString());
        if (state.attempted) ids.put("Команда", state.id.toString()); facts.add(PresenceDetails.technical(ids));
        message.setText(!PresencePanel.isAdmin() ? "Нужны права администратора." : !serviceEnabled() ? "Завершение сеансов выключено."
                : !state.attempted && !current.getAsBoolean() ? "Адресат или сведения изменились. Обновите список." : state.message);
    }
    void refreshStatus() {
        if (!PresencePanel.isAdmin() || !serviceEnabled() || !state.attempted) { update(); return; }
        check.run(); refresh.run(); update();
    }
    @ClientCallable public void refreshTerminationDialog() {
        if (isOpened() && isAttached() && state.attempted && !SessionTerminationPanel.finished(state)) refreshStatus();
    }
    private void send() {
        if (!PresencePanel.isAdmin() || !serviceEnabled() || !current.getAsBoolean() || state.attempted && !state.retry) { update(); return; }
        if (requiresSelfConfirmation() && !confirmSelf.getValue()) { update(); return; }
        if (!state.attempted) {
            if (reason.getValue().isBlank() || reason.getValue().length() > 500) { reason.setInvalid(true); reason.setErrorMessage("Укажите причину от 1 до 500 символов."); return; }
            state.reason = reason.getValue().strip();
        }
        reason.setInvalid(false); state.attempted = true; state.retry = false; state.rejected = false;
        try {
            Command saved = service.request(state.id, target, state.reason);
            if (!state.id.equals(saved.commandId()) || !target.equals(saved.target())) throw new IllegalStateException("Command address changed");
            state.command = saved;
            state.message = "Запрос сохранён. Ожидается ответ JVM владельца.";
        } catch (PendingCommandException pending) {
            state.id = pending.commandId(); state.command = null; state.inspection = null; state.message = "Уже есть ожидающая команда. Проверяется её результат.";
        } catch (AuditUnavailableException error) {
            state.retry = true; state.message = "Аудит запроса не подтверждён. Проверьте прежний ID перед повторной отправкой.";
        } catch (OutcomeUnknownException error) {
            state.retry = true; state.message = "Результат отправки не подтверждён. Проверьте команду; повторная отправка использует тот же ID.";
        } catch (AccessDeniedException denied) { state.rejected = true; state.message = "Для завершения сеанса нужны права администратора."; }
        catch (TargetUnavailableException unavailable) { state.rejected = true; state.message = switch (unavailable.code()) {
            case "UNSUPPORTED" -> "JVM не поддерживает завершение сеанса.";
            case "STALE" -> "Сведения об адресате устарели. Обновите список.";
            case "NOT_FOUND" -> "Адресат не найден. Обновите список.";
            default -> "Сеанс уже изменился или завершён. Обновите список.";
        }; }
        catch (RequestConflictException conflict) { state.rejected = true; state.message = "Этот ID уже принадлежит другому запросу. Новая команда не отправлена."; }
        catch (RuntimeException error) { state.retry = true; state.message = "Результат отправки не подтверждён. Проверьте прежний ID; не создавайте новую команду вслепую."; }
        // A failed inspection must not erase the send failure explanation.
        String explanation = state.message; check.run(); if (state.inspection == null) state.message = explanation;
        refresh.run(); update();
    }
}
