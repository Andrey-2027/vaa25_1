package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.HashMap;
import java.util.Map;
import org.ipro.telemetry.api.RegistryOperations;
import org.ipro.telemetry.api.RegistryReader;

/** Only selected registry evidence is decoded. No journal/service access in the renderer. */
final class PresenceDetails extends VerticalLayout {
    interface Actions {
        void journal(UUID key, boolean session, boolean userOnly, String operationId);
        void owner(UUID sessionKey);
    }
    private final Duration staleAfter, idleAfter;
    private final Actions actions;
    private final Map<String, Boolean> sessionSections = new HashMap<>(), instanceSections = new HashMap<>();
    private Map<String, Boolean> sectionPreferences;
    private Div sectionBody;
    PresenceDetails(Duration staleAfter, Duration idleAfter, Actions actions) {
        if (staleAfter.isNegative() || staleAfter.isZero() || idleAfter.isNegative() || idleAfter.isZero())
            throw new IllegalArgumentException("Invalid presence display thresholds");
        this.staleAfter = staleAfter; this.idleAfter = idleAfter; this.actions = actions;
        setWidthFull(); setPadding(false); setSpacing(false); addClassName("tl-presence-details");
    }
    void clear() { removeAll(); sectionBody = null; }
    private void begin(Map<String, Boolean> preferences) {
        clear(); sectionPreferences = preferences;
    }
    void session(RegistryReader.Session value, RegistryReader.Instance owner, Instant readAt, boolean enabled, boolean journalAvailable) {
        session(value, owner, readAt, enabled, journalAvailable, null);
    }
    void session(RegistryReader.Session value, RegistryReader.Instance owner, Instant readAt, boolean enabled, boolean journalAvailable,
                 com.vaadin.flow.component.Component trace) {
        session(value, owner, readAt, enabled, journalAvailable, trace, null);
    }
    void session(RegistryReader.Session value, RegistryReader.Instance owner, Instant readAt, boolean enabled, boolean journalAvailable,
                 com.vaadin.flow.component.Component trace, com.vaadin.flow.component.Component termination) {
        begin(sessionSections); var details = RegistryOperations.read(value.operationDetails());
        var navigation = new HorizontalLayout(
                action("Журнал сеанса", enabled && journalAvailable, () -> actions.journal(value.sessionKey(), true, false, null)),
                action("Журнал пользователя", enabled && journalAvailable, () -> actions.journal(value.sessionKey(), true, true, null)),
                action("К экземпляру JVM", enabled, () -> actions.owner(value.sessionKey())));
        navigation.setWrap(true);navigation.addClassName("tl-presence-actions");add(navigation);
        heading("Сейчас");
        field("Состояние сеанса", switch(value.state()) {case "ACTIVE" -> "Открыт"; case "CLOSING" -> "Закрывается";
            case "ENDED" -> "Завершён"; case "REVOKED" -> "Отозван"; default -> value.state();});
        if ("CLOSING".equals(value.state())) {
            var closure = RegistryOperations.readClosure(value.operationDetails());
            if (closure != null) {
                field("Закрытие", closure.delayed() ? "Завершение задерживается" : "Ожидает физического закрытия");
                field("Ожидание", switch (closure.state()) {
                    case "WAITING_REQUESTS" -> "Завершаются ранее допущенные запросы или операции";
                    case "WAITING_LOCK" -> "Занята блокировка сеанса Vaadin";
                    case "WAITING_LIFECYCLE" -> "Завершается жизненный цикл HTTP / Vaadin";
                    case "ERROR" -> "Закрытие будет повторено после ошибки";
                    default -> "Попытка закрытия ожидает выполнения";
                });
                field("Прошло", Duration.ofMillis(closure.waitMillis()).toSeconds() + " с");
                if (closure.error() != null) field("Ошибка закрытия", closure.error());
            }
        }
        field("Сведения сеанса", freshness(value.publishedAt(), readAt));
        field("Последнее действие", event(value.lastActionAt(), details.actionObserved(), readAt));
        if (value.lastActionAt() != null && !value.lastActionAt().isAfter(readAt))
            field("Давность действия", Duration.between(value.lastActionAt(), readAt).compareTo(idleAfter) >= 0
                    ? "Давно не было наблюдаемого действия; это не автоматический выход" : "Недавно наблюдалось действие");
        field("Ответ браузера", event(value.lastBrowserAt(), details.browserObserved(), readAt));
        field("Активная форма", missing(value.activeForm()));
        var coverage = new Span("ⓘ Наблюдаемые события");coverage.addClassName("tl-presence-hint");
        coverage.setTitle("Действия учитываются только при наблюдении. Ответ браузера и heartbeat не означают действие пользователя.");sectionBody.add(coverage);
        if (trace != null) { heading("TRACE"); sectionBody.add(trace); }
        if (termination != null) { heading("Завершение сеанса"); sectionBody.add(termination); }
        heading("За 15 минут · по этому сеансу");
        field("Медленные", counter(value.slowCount15m()));
        field("Ошибки", counter(value.errorCount15m()));
        if (Boolean.TRUE.equals(details.errorsLimited())) field("Полнота счётчика ошибок", "Ограничен размером дедупликации; возможен недосчёт");
        operations(details, owner.runningCount() == null ? null : value.runningCount(), value.sessionKey(), true, readAt, enabled && journalAvailable);
        heading("Сеанс");
        field("Вход", value.loginAt() == null ? "Время входа неизвестно" : timestamp(value.loginAt(), readAt));
        field("Опубликовано", timestamp(value.publishedAt(), readAt));
        field("Состояние с", timestamp(value.stateChangedAt(), readAt));
        if (value.endReason() != null) field("Причина завершения", value.endReason());
        heading("JVM-владелец");
        field("Экземпляр", owner.instanceId());
        field("Компьютер / сборка", owner.computer() + " / " + missing(owner.build()));
        field("Сведения JVM", freshness(owner.heartbeatAt(), readAt));
        heading("Технические сведения",false);
        field("Ключ сеанса",value.sessionKey().toString()); field("Запуск JVM",owner.runId().toString());
        sectionBody.add(action("Копировать запуск JVM",enabled,() -> TelemetryUi.copyText(owner.runId().toString())));
    }
    void instance(RegistryReader.Instance value, Instant readAt, boolean enabled, boolean journalAvailable) {
        begin(instanceSections);
        add(action("Журнал JVM", enabled && journalAvailable, () -> actions.journal(value.runId(), false, false, null)));
        heading("Экземпляр JVM");
        field("Состояние JVM", "STOPPED".equals(value.state()) ? "Штатно остановлена (STOPPED)"
                : "UP".equals(value.state()) ? "Без отметки остановки (UP); отклик оценивается отдельно" : value.state());
        field("Сведения JVM", freshness(value.heartbeatAt(), readAt));
        field("Регистрация", timestamp(value.registeredAt(), readAt)); field("Heartbeat", timestamp(value.heartbeatAt(), readAt));
        if (value.endedAt() != null) field("Остановка", timestamp(value.endedAt(), readAt));
        field("Компьютер", value.computer()); field("PID / порт", value.pid() + " / " + missing(value.port()));
        field("Среда", value.kind()); field("Сборка", missing(value.build()));
        heading("Запись журнала");
        boolean writer = value.capabilities().contains("WRITER_COUNTERS");
        field("Очередь записи", writer ? String.valueOf(value.queueDepth()) : "Нет покрытия");
        field("Потерянные события", writer ? String.valueOf(value.droppedEvents()) : "Нет покрытия");
        field("Ошибки записи", writer ? String.valueOf(value.writeErrors()) : "Нет покрытия");
        if (writer && (value.queueDepth() > 0 || value.droppedEvents() > 0 || value.writeErrors() > 0))
            field("Здоровье записи", "Есть очередь, потери или ошибки; возможны неполные сведения журнала");
        operations(RegistryOperations.read(value.operationDetails()), value.runningCount(), value.runId(), false, readAt, enabled && journalAvailable);
        heading("Технические сведения",false);
        field("Запуск JVM",value.runId().toString());
        field("Протокол",String.valueOf(value.protocolVersion()));
        field("Возможности",value.capabilities().isEmpty()?"Не объявлены":String.join(", ",value.capabilities().stream().sorted().toList()));
        field("Версия снимка",String.valueOf(value.snapshotVersion()));
        field("Синхронизация часов",value.clockAgeMs()==null?"Неизвестна":value.clockAgeMs()+" мс на момент публикации");
    }
    private void operations(RegistryOperations details, Integer total, UUID key, boolean session, Instant readAt, boolean enabled) {
        heading(session ? "Выполняемые операции" : "Операции без действующего сеанса"); field("Всего на момент публикации", counter(total));
        if (details.state() != RegistryOperations.State.AVAILABLE) field("Описания операций", switch(details.state()) {
            case MISSING -> "Не записаны"; case UNSUPPORTED -> "Неизвестная версия сохранённого формата";
            case INVALID -> "Сохранённые подробности повреждены или превышают предел"; default -> "";
        });
        if (details.state() == RegistryOperations.State.AVAILABLE && total != null) {
            for (var operation : details.running()) operation(operation, key, session, enabled);
            if (total == 0 && details.running().isEmpty()) field("Выполнение", "Выполняющихся операций нет");
            if (details.limited() || total > details.running().size()) field("Покрытие списка операций", "Показано описаний: " + details.running().size() + " из " + total + "; сохраняется до пяти");
        }
        if (total == null) field("Покрытие операций", "Нет покрытия: нулевое число операций не подтверждено");
        if (session) {
            heading("Последняя завершённая операция");
            if (details.lastCompleted() == null) field("Завершение", details.state() == RegistryOperations.State.AVAILABLE ? "В снимке не записано" : "Нет сведений");
            else {
                operation(details.lastCompleted().operation(), key, true, enabled);
                field("Время завершения", details.lastCompleted().completedAt() == null ? "Операция завершилась, время неизвестно" : timestamp(details.lastCompleted().completedAt(), readAt));
            }
        }
    }
    private void operation(RegistryOperations.Operation operation, UUID key, boolean session, boolean enabled) {
        field("Операция", DiagnosticsNames.operation(operation.label()));
        if (operation.operationId() != null) sectionBody.add(technical(java.util.Map.of("Код операции",operation.operationId()),enabled));
        field("Длительность на момент публикации", operation.durationMs() == null ? "Неизвестна" : operation.durationMs() + " мс");
        sectionBody.add(action("Найти операцию в журнале", enabled, () -> actions.journal(key, session, false, operation.operationId())));
    }
    String freshness(Instant published, Instant readAt) {
        if (published == null) return "Давность неизвестна: время публикации не записано";
        if (published.isAfter(readAt)) return "Давность неизвестна: время публикации позже снимка";
        return (Duration.between(published, readAt).compareTo(staleAfter) > 0 ? "Устаревшие сведения · " : "Свежие сведения · ") + age(published, readAt);
    }
    static String event(Instant at, Boolean observed, Instant readAt) {
        if (at != null) return timestamp(at, readAt);
        if (Boolean.TRUE.equals(observed)) return "Событие было, время неизвестно";
        if (Boolean.FALSE.equals(observed)) return "Не наблюдалось";
        return "Нет сведений о событии (старый или неполный снимок)";
    }
    static String timestamp(Instant at, Instant readAt) {
        return at == null ? "Время не записано" : TelemetryUi.formatTime(at) + " МСК · " + age(at, readAt);
    }
    static String age(Instant at, Instant readAt) {
        if (at == null || readAt == null || at.isAfter(readAt)) return "давность неизвестна";
        long seconds = Duration.between(at, readAt).getSeconds();
        return seconds < 60 ? seconds + " с назад" : seconds < 3600 ? seconds / 60 + " мин назад"
                : seconds < 86400 ? seconds / 3600 + " ч назад" : seconds / 86400 + " дн назад";
    }
    static Long ageMillis(Instant at, Instant readAt) {
        if (at == null || readAt == null || at.isAfter(readAt)) return null;
        try { return Duration.between(at, readAt).toMillis(); } catch (ArithmeticException tooOld) { return null; }
    }
    private static String missing(Object value) { return value == null || value.toString().isBlank() ? "Не записано" : value.toString(); }
    private static String counter(Integer value) { return value == null || value < 0 ? "Нет покрытия" : String.valueOf(value); }
    private void heading(String text) { heading(text,true); }
    private void heading(String text,boolean openedByDefault) {
        sectionBody = new Div(); sectionBody.setWidthFull();
        var preferences = sectionPreferences;
        var section = new Details(text,sectionBody);
        section.setWidthFull(); section.addClassName("tl-presence-section");
        section.setOpened(preferences.getOrDefault(text,openedByDefault));
        section.addOpenedChangeListener(event -> {
            if (section.getParent().orElse(null) == this) preferences.put(text,event.isOpened());
        });
        add(section);
    }
    private void field(String label, String value) {
        sectionBody.add(fact(label,value));
    }
    static Div fact(String label,String value) {
        var caption = new Span(label + ":"); caption.addClassName("tl-presence-label");
        var content = new Span(value); content.addClassName("tl-presence-value");
        var row = new Div(caption, content); row.addClassName("tl-presence-fact");return row;
    }
    static Details technical(java.util.Map<String,String> values) {
        return technical(values,true);
    }
    static Details technical(java.util.Map<String,String> values, boolean enabled) {
        var body=new com.vaadin.flow.component.orderedlayout.VerticalLayout(); body.setPadding(false); body.setSpacing(false);
        values.forEach((label,value) -> {
            if (value == null || value.isBlank()) return;
            var copy=new Button("Копировать",event -> TelemetryUi.copyText(value));
            copy.setEnabled(enabled);
            copy.getElement().setAttribute("aria-label","Копировать: " + label);
            copy.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
            body.add(fact(label,value),copy);
        });
        var details=new Details("Технические сведения",body); details.setWidthFull(); details.setOpened(false);
        return details;
    }
    private static Button action(String title, boolean enabled, Runnable callback) {
        var button = new Button(title, event -> callback.run()); button.setEnabled(enabled);
        button.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY); return button;
    }
}
