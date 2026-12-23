package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.ScopeType;
import org.springframework.security.access.AccessDeniedException;

/** A command is bound to the displayed registry generation and the exact observed window. */
final class TraceCommandDialog extends Dialog {
    private final TraceService service;
    private final RegistryReader.Session session;
    private final Map<String,TraceService.Window> windows;
    private final BooleanSupplier current;
    private final Runnable refresh;
    private final int userCount, allCount;
    private final Select<ScopeType> scope = new Select<>();
    private final IntegerField minutes = new IntegerField("Срок, мин");
    private final TextArea reason = new TextArea("Причина");
    private final Checkbox confirmAll = new Checkbox("Подтверждаю действие для всех пользователей");
    private final Span coverage = new Span(), window = new Span(), message = new Span();
    private final Button start = new Button("Включить TRACE",e -> execute(false));
    private final Button stop = new Button("Остановить окно",e -> execute(true));
    private final Button traces = new Button("Трассы сеанса");
    private final VerticalLayout technicalBody=new VerticalLayout();
    private final com.vaadin.flow.component.details.Details technical = new com.vaadin.flow.component.details.Details("Технические сведения",technicalBody);
    private java.util.UUID requestId, resultWindowId;
    private BooleanSupplier navigationAvailable = () -> false;
    void onSessionTraces(BooleanSupplier available,Runnable navigate) {
        navigationAvailable=available; traces.setVisible(true); traces.setEnabled(available.getAsBoolean());
        traces.addClickListener(event -> { if (navigationAvailable.getAsBoolean()) { close(); navigate.run(); } });
    }
    private boolean completed;
    TraceCommandDialog(TraceService service, RegistryReader.Session session, Map<String,TraceService.Window> windows,
                       int userCount, int allCount, BooleanSupplier current, Runnable refresh) {
        this(service, session, windows, userCount, allCount, current, current, refresh);
    }
    private final BooleanSupplier canStart;
    TraceCommandDialog(TraceService service, RegistryReader.Session session, Map<String,TraceService.Window> windows,
                       int userCount, int allCount, BooleanSupplier current, BooleanSupplier canStart, Runnable refresh) {
        this.service=service; this.session=session; this.windows=Map.copyOf(windows); this.current=current;
        this.refresh=refresh; this.userCount=userCount; this.allCount=allCount;
        this.canStart=canStart;
        setHeaderTitle("Управление TRACE · " + session.userId()); setWidth("520px"); setMaxWidth("95vw");
        scope.setLabel("Область"); scope.setItems(ScopeType.values());
        scope.setItemLabelGenerator(value -> switch(value) { case SESSION -> "Этот сеанс"; case USER -> "Пользователь"; case ALL -> "Все пользователи"; });
        scope.setValue(ScopeType.SESSION); scope.setWidth("210px");
        minutes.setMin(1); minutes.setMax(60); minutes.setValue(5); minutes.setStepButtonsVisible(true); minutes.setWidth("150px");
        reason.setWidthFull(); reason.setMaxLength(500); reason.setRequiredIndicatorVisible(true);
        reason.setMinHeight("70px"); reason.setMaxHeight("120px");
        reason.setValueChangeMode(com.vaadin.flow.data.value.ValueChangeMode.EAGER);
        for (var field : java.util.List.of(coverage,window,message)) {
            field.setWidthFull(); field.getStyle().set("overflow-wrap","anywhere").set("font-size","var(--lumo-font-size-s)");
        }
        message.getElement().setAttribute("role","status");
        var fields = new HorizontalLayout(scope,minutes); fields.setAlignItems(HorizontalLayout.Alignment.END); fields.setWrap(true);
        technicalBody.setPadding(false); technicalBody.setSpacing(false); technical.setWidthFull(); technical.setOpened(false);
        traces.setVisible(false);
        var body = new VerticalLayout(fields,coverage,window,reason,confirmAll,
                new Span("Подробный сбор влияет на производительность. Другие области могут продолжать TRACE."),message,traces,technical);
        body.setPadding(false); body.setSpacing(false); add(body);
        getFooter().add(stop,start,new Button("Закрыть",e -> close()));
        scope.addValueChangeListener(e -> update()); confirmAll.addValueChangeListener(e -> update()); update();
    }
    private Scope target() {
        return switch(scope.getValue()) { case SESSION -> Scope.session(session.runId(),session.sessionKey(),session.userId());
            case USER -> Scope.user(session.userId()); case ALL -> Scope.all(); };
    }
    private void update() {
        var target = target(); var previous = windows.get(target.key());
        int count = switch(target.type()) { case SESSION -> 1; case USER -> userCount; case ALL -> allCount; };
        coverage.setText("Область: " + (target.type() == ScopeType.ALL ? "вся общая БД" : target.type() == ScopeType.USER ? session.userId() : "этот сеанс · " + session.userId())
                + " · сеансов в снимке: " + count + (target.type() == ScopeType.SESSION ? "" : ". Окно действует и на последующие входы до истечения срока."));
        window.setText(previous == null ? "" : "Окно действует до " + TelemetryUi.formatTime(previous.traceUntil()) + " МСК");
        window.setVisible(previous != null);
        technicalBody.removeAll();
        var ids=new java.util.LinkedHashMap<String,String>(); ids.put("Ключ сеанса",session.sessionKey().toString()); ids.put("Запуск JVM",session.runId().toString());
        if (previous != null) ids.put("Исходное окно TRACE",previous.windowId().toString());
        if (requestId != null) ids.put("Запрос",requestId.toString());
        if (resultWindowId != null) ids.put("Сохранённое окно TRACE",resultWindowId.toString());
        ids.forEach((label,value) -> { technicalBody.add(PresenceDetails.fact(label,value));
            var copy=new Button("Копировать",event -> TelemetryUi.copyText(value)); copy.getElement().setAttribute("aria-label","Копировать: " + label);
            copy.addThemeVariants(com.vaadin.flow.component.button.ButtonVariant.LUMO_SMALL,com.vaadin.flow.component.button.ButtonVariant.LUMO_TERTIARY); technicalBody.add(copy); });
        traces.setEnabled(navigationAvailable.getAsBoolean());
        confirmAll.setVisible(target.type() == ScopeType.ALL);
        boolean enabled = !completed && current.getAsBoolean() && (target.type() != ScopeType.ALL || confirmAll.getValue());
        boolean recording;
        try { recording=service.startAvailability() == TraceService.StartAvailability.AVAILABLE; }
        catch (RuntimeException unavailable) { recording=false; }
        start.setText(previous == null ? "Включить TRACE" : "Заменить окно TRACE"); start.setEnabled(enabled && recording && canStart.getAsBoolean());
        stop.setEnabled(enabled && previous != null && (target.type() == ScopeType.SESSION || canStart.getAsBoolean()));
        scope.setEnabled(!completed); minutes.setEnabled(!completed); reason.setEnabled(!completed); confirmAll.setEnabled(!completed);
        if (!recording && message.getText().isEmpty()) message.setText("Включение недоступно: проверьте запись журнала и приёмник событий. Остановка доступна отдельно.");
    }
    private void execute(boolean stopping) {
        if (completed) return;
        if (!current.getAsBoolean()) { message.setText("Адресат или снимок изменился. Закройте окно и обновите список."); update(); return; }
        if (scope.getValue() == ScopeType.ALL && !confirmAll.getValue()) return;
        var target=target(); var previous=windows.get(target.key());
        if ((!stopping || target.type() != ScopeType.SESSION) && !canStart.getAsBoolean()) {
            message.setText("Сведения об адресате устарели. Доступна только остановка существующего окна этого сеанса. Для нового сбора обновите список.");
            update(); return;
        }
        if (stopping && previous == null) return;
        if (reason.getValue().isBlank()) { reason.setInvalid(true); reason.setErrorMessage("Укажите причину действия."); return; }
        if (!stopping && (minutes.getValue() == null || minutes.getValue() < 1 || minutes.getValue() > 60)) {
            minutes.setInvalid(true); minutes.setErrorMessage("От 1 до 60 минут."); return;
        }
        try {
            var result=service.changeWindow(target,previous == null ? null : previous.windowId(),stopping ? null : minutes.getValue(),reason.getValue());
            requestId=result.requestId(); resultWindowId=result.window() == null ? null : result.window().windowId();
            completed=true; refresh.run();
            message.setText((stopping ? "Остановка этого окна запрошена; другие области могут продолжать TRACE. Применение ожидается после синхронизации JVM. "
                    : "Окно сохранено; фактическое применение проверяется в карточке. ")
                    + (result.auditConfirmed() ? "Аудит подтверждён." : "ВНИМАНИЕ: окно изменено, аудит команды подтверждён не полностью. Не повторяйте команду."));
        } catch (TraceService.AuditUnavailableException failure) {
            message.setText("Аудит запроса не подтверждён. Изменение окна не выполнялось. Проверьте запись журнала.");
        } catch (TraceService.WindowConflictException failure) {
            completed=true; refresh.run(); message.setText("Окно уже изменено другим запросом. Новое окно не затронуто. Закройте диалог и проверьте карточку.");
        } catch (TraceService.StartUnavailableException failure) {
            message.setText(TraceActions.unavailable(failure.availability()));
        } catch (AccessDeniedException failure) { completed=true; message.setText("Для управления TRACE нужны права администратора."); }
        catch (IllegalArgumentException failure) { completed=true; refresh.run(); message.setText("Проверьте срок и причину. Сеанс может быть завершён, устареть или не поддерживать TRACE. Обновите список."); }
        catch (RuntimeException failure) {
            completed=true; refresh.run(); message.setText("Результат команды не подтверждён. Проверьте БД и обновите состояние; не повторяйте команду вслепую.");
        }
        update();
    }
}
