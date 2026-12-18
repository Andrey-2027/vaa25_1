package org.ip.views.admin;

import com.vaadin.flow.component.ClientCallable;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.SessionTerminationService;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.springframework.security.access.AccessDeniedException;

/** Only the selected login is inspected. Unknown request IDs survive dialog close/selection changes. */
final class SessionTerminationPanel extends VerticalLayout {
    static final class Request {
        UUID id = UUID.randomUUID();
        String reason = "";
        boolean attempted, retry, readFailed, rejected;
        Command command;
        Inspection inspection;
        String message = "";
    }
    private final SessionTerminationService service;
    private final Map<Target, Request> requests = new LinkedHashMap<>();
    private final BooleanSupplier canSubmit;
    private final Runnable refresh;
    private RegistryReader.Session selected;
    private RegistryReader.Instance owner;
    private boolean available, active;
    private SessionTerminationDialog dialog;
    SessionTerminationPanel(SessionTerminationService service, BooleanSupplier canSubmit, Runnable refresh) {
        this.service = service; this.canSubmit = canSubmit; this.refresh = refresh;
        setWidthFull(); setPadding(false); setSpacing(false);
        addAttachListener(event -> getElement().executeJs("""
                if(this.__sessionTerminationTimer)return;
                const tick=()=>{if(!this.isConnected){delete this.__sessionTerminationTimer;return;}
                  if(this.terminationActive&&!document.hidden&&this.getClientRects().length)this.$server.refreshTermination();
                  this.__sessionTerminationTimer=setTimeout(tick,5000);};
                this.__sessionTerminationTimer=setTimeout(tick,5000);
                """));
    }
    void active(boolean value) { active = value; getElement().setProperty("terminationActive", value); }
    void show(RegistryReader.Session session, RegistryReader.Instance instance, boolean enabled) {
        selected = session; owner = instance; available = enabled;
        if (dialog != null) dialog.selectionChanged();
        render();
    }
    void suspend() { available = false; removeAll(); if (dialog != null) dialog.selectionChanged(); }
    private Target target() { return selected == null ? null : new Target(selected.runId(), selected.sessionKey(), selected.userId()); }
    private void render() {
        removeAll(); if (selected == null) return;
        Request request = requests.get(target());
        if (request != null && request.attempted) {
            add(PresenceDetails.fact("Команда", commandText(request)));
            if (auditPending(request)) add(PresenceDetails.fact("Аудит", "Результат не подтверждён в SECURITY-журнале"));
        }
        var action = new Button(request != null && request.attempted ? "Команда завершения" : "Завершить сеанс", event -> open());
        action.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
        action.setEnabled(available && PresencePanel.isAdmin() && (request != null && request.attempted || canSubmit.getAsBoolean()));
        var check = new Button("Проверить результат", event -> checkSelected());
        check.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        check.setVisible(request != null && request.attempted); check.setEnabled(available && PresencePanel.isAdmin());
        var actions = new HorizontalLayout(action, check); actions.setWrap(true); actions.addClassName("tl-presence-actions"); add(actions);
        if (request != null && request.attempted && canStartAgain(request) && available && canSubmit.getAsBoolean()) {
            var again = new Button("Новый запрос", event -> {
                if (available && PresencePanel.isAdmin() && canSubmit.getAsBoolean() && canStartAgain(request)) { requests.remove(target()); open(); }
            });
            again.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY); actions.add(again);
        }
        if (request == null && !canSubmit.getAsBoolean()) {
            var hint = new Span("Завершение доступно для открытого сеанса с актуальными сведениями и поддержкой JVM.");
            hint.addClassName("tl-presence-hint"); add(hint);
        }
    }
    void open() {
        if (!available || !PresencePanel.isAdmin() || selected == null) return;
        Target bound = target(); Request request = requests.get(bound);
        if (request == null) {
            if (!canSubmit.getAsBoolean()) return;
            if (requests.size() >= 128) requests.entrySet().removeIf(entry -> !entry.getValue().attempted || finished(entry.getValue()));
            if (requests.size() >= 128) { add(new Span("Сначала проверьте результаты ранее отправленных команд.")); return; }
            request = new Request(); requests.put(bound, request);
        }
        if (dialog != null && dialog.isOpened()) { dialog.close(); }
        Request state = request;
        dialog = new SessionTerminationDialog(service, bound, selected, owner, state,
                () -> available && bound.equals(target()) && canSubmit.getAsBoolean(),
                () -> { inspect(service, bound, state); render(); }, () -> { render(); refresh.run(); });
        dialog.open();
    }
    void checkSelected() {
        if (!available || !PresencePanel.isAdmin()) return;
        Request state = requests.get(target()); if (state == null || !state.attempted) return;
        inspect(service, target(), state); render(); refresh.run();
    }
    @ClientCallable public void refreshTermination() {
        if (!active || !isAttached() || !available || !PresencePanel.isAdmin() || dialog != null && dialog.isOpened()) return;
        Request state = requests.get(target()); if (state == null || !state.attempted || finished(state)) return;
        checkSelected();
    }
    static void inspect(SessionTerminationService service, Target target, Request state) {
        if (!state.attempted || !PresencePanel.isAdmin()) return;
        try {
            var found = service.inspect(state.id);
            if (found.isPresent()) {
                if (!target.equals(found.get().command().target()) || !state.id.equals(found.get().command().commandId())) throw new IllegalStateException("Command address changed");
                state.inspection = found.get(); state.command = found.get().command(); state.retry = false; state.rejected = false; state.message = "";
            } else if (state.inspection == null && state.command == null) { if (!state.rejected) state.message = "Команда пока не найдена. Результат отправки не подтверждён."; }
            else throw new IllegalStateException("Previously observed command disappeared");
            state.readFailed = false;
        } catch (AccessDeniedException denied) { state.readFailed = true; state.message = "Для чтения команды нужны права администратора."; }
        catch (RuntimeException error) { state.readFailed = true; state.message = "Не удалось проверить результат. Показаны последние полученные сведения."; }
    }
    static boolean auditPending(Request request) {
        Command command = command(request);
        return command != null && SessionTerminationService.RESULT_AUDIT_UNCONFIRMED.equals(command.resultMessage());
    }
    static Command command(Request state) { return state.inspection == null ? state.command : state.inspection.command(); }
    static boolean canStartAgain(Request state) {
        Command command = command(state);
        return state.rejected || command != null && command.state() != State.PENDING && command.state() != State.DONE && !auditPending(state) && !state.readFailed;
    }
    static boolean finished(Request state) {
        if (state.rejected) return true;
        if (state.readFailed || state.inspection == null || auditPending(state)) return false;
        return state.inspection.command().state() != State.PENDING && (state.inspection.command().state() != State.DONE
                || state.inspection.session() != null && "ENDED".equals(state.inspection.session().state()));
    }
    static String commandText(Request state) {
        if (state.rejected) return "Запрос отклонён";
        var command = command(state);
        if (command == null) return state.attempted ? "Результат отправки не подтверждён" : "Не отправлена";
        return switch (command.state()) {
            case PENDING -> state.inspection != null && !command.expiresAt().isAfter(state.inspection.readAt()) ? "Срок истёк, результат не подтверждён" : "Ожидает исполнения владельцем";
            case DONE -> "NOT_FOUND".equals(command.resultCode()) ? "Вход у владельца не найден" : "Отзыв подтверждён";
            case EXPIRED -> "Срок истёк до применения; отзыв не выполнялся";
            case UNSUPPORTED -> "JVM не поддерживает эту команду";
            case FAILED -> "Команда отклонена до отзыва";
        };
    }
}
