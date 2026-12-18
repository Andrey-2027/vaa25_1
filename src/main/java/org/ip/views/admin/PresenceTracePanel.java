package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.RegistryReader;

/** One card/one window, with a bound response and actions. No journal work on grid filtering/sorting. */
final class PresenceTracePanel extends VerticalLayout {
    record Target(UUID sessionKey, UUID windowId, long eventId) { }
    private record Key(UUID session, UUID window, long snapshot) { }
    private enum Evidence { UNCHECKED, FOUND, NOT_FOUND, ERROR }
    private final OperationJournal journal;
    private final Consumer<Target> navigation;
    private Key key;
    private Evidence evidence = Evidence.UNCHECKED;
    private OperationJournal.SavedTrace saved;
    private RegistryReader.Session session;
    private PresenceTraceState state;
    private Instant readAt;
    private boolean available;
    private Runnable management;
    private java.util.function.BooleanSupplier managementAvailable = () -> false;
    private java.util.function.Consumer<UUID> sessionTraces;
    void onSessionTraces(java.util.function.Consumer<UUID> action) { sessionTraces=action; }
    void onManagement(Runnable action, java.util.function.BooleanSupplier enabled) { management=action; managementAvailable=enabled; }
    PresenceTracePanel(OperationJournal journal, Consumer<Target> navigation) {
        this.journal = journal; this.navigation = navigation;
        setWidthFull(); setPadding(false); setSpacing(false);
    }
    void show(RegistryReader.Session session, PresenceTraceState state, Instant readAt, long snapshot, boolean enabled) {
        Key next = new Key(session.sessionKey(), state.lookupWindow(), snapshot);
        boolean changed = !next.equals(key);
        if (changed) { evidence = Evidence.UNCHECKED; saved = null; }
        key = next; this.session = session; this.state = state; this.readAt = readAt; available = enabled;
        render();
        if (changed && enabled && next.window() != null) check(next);
    }
    void suspend() { available = false; }
    private boolean current(Key expected) { return available && expected.equals(key) && expected.window() != null; }
    private void check(Key expected) {
        if (!current(expected)) return;
        evidence = Evidence.UNCHECKED; saved = null; render();
        try {
            var result = journal.findTrace(expected.session(), expected.window());
            if (!current(expected)) return;
            saved = result.orElse(null); evidence = saved == null ? Evidence.NOT_FOUND : Evidence.FOUND;
        } catch (RuntimeException failure) {
            if (!current(expected)) return;
            saved = null; evidence = Evidence.ERROR;
        }
        render();
    }
    private void render() {
        removeAll();
        add(PresenceDetails.fact("Запрос / применение",state.status()));
        if (!state.source().isEmpty()) add(PresenceDetails.fact("Область", state.source()));
        var technical=new java.util.LinkedHashMap<String,String>();
        if (key.window() != null) technical.put("Окно TRACE",key.window().toString());
        if (state.requested() != null) {
            add(PresenceDetails.fact("До", TelemetryUi.formatTime(state.requested().traceUntil()) + " МСК"));
        }
        if (session.appliedTraceWindowId() != null) {
            if (!session.appliedTraceWindowId().equals(key.window()))
                technical.put("Подтверждённое окно",session.appliedTraceWindowId().toString());
            if (session.appliedTraceUntil() != null && (state.requested() == null || !session.appliedTraceUntil().equals(state.requested().traceUntil())))
                add(PresenceDetails.fact("Подтверждено до",TelemetryUi.formatTime(session.appliedTraceUntil()) + " МСК"));
            add(PresenceDetails.fact("Момент применения", session.traceAppliedAt() == null ? "Время неизвестно"
                    : TelemetryUi.formatTime(session.traceAppliedAt()) + " МСК · " + PresenceDetails.age(session.traceAppliedAt(), readAt)));
        }
        add(PresenceDetails.fact("Сохранённая трасса",switch(evidence) {
            case UNCHECKED -> "Не проверено"; case FOUND -> "Получена трасса";
            case NOT_FOUND -> "Пока не найдена · это не отказ применения"; case ERROR -> "Ошибка проверки · повторите чтение";
        }));
        Key expected = key;
        var check = new Button("Проверить трассу", event -> check(expected));
        check.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
        check.setEnabled(current(expected));
        var actions = new com.vaadin.flow.component.orderedlayout.HorizontalLayout(check);
        actions.setWrap(true); actions.addClassName("tl-presence-actions");
        if (sessionTraces != null) {
            var traces=new Button("Трассы сеанса",event -> { if (available && expected.equals(key)) sessionTraces.accept(expected.session()); });
            traces.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY); traces.setEnabled(available); actions.add(traces);
        }
        if (management != null) {
            var manage=new Button("Управление TRACE",event -> { if (available && expected.equals(key)) management.run(); });
            manage.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
            manage.setEnabled(available && managementAvailable.getAsBoolean()); actions.add(manage);
        }
        if (saved != null) {
            var found = saved;
            add(PresenceDetails.fact("Запись",found.operation() + " · " + TelemetryUi.formatTime(found.startedAt()) + " МСК"));
            var open = new Button("Открыть полученную трассу", event -> {
                if (current(expected) && saved != null && saved.eventId() == found.eventId())
                    navigation.accept(new Target(expected.session(), expected.window(), found.eventId()));
            });
            open.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
            open.setEnabled(current(expected)); actions.add(open);
        }
        add(actions);
        if (!technical.isEmpty()) add(PresenceDetails.technical(technical));
    }
}
