package org.ip.views.admin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.server.streams.DownloadEvent;
import com.vaadin.flow.server.streams.DownloadHandler;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.UserContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** Shared local TRACE controls and fresh, administrator-checked database downloads. */
final class TraceActions extends VerticalLayout {
    record Context(TraceService trace, java.util.function.LongFunction<String> source,
                   java.util.function.BiFunction<Long,Boolean,String> exporter, java.util.function.Supplier<String> health) { }
    private final Context context;
    private final TextField user = new TextField("Пользователь TRACE");
    private final Checkbox all = new Checkbox("Для всех пользователей");
    private final ComboBox<Integer> minutes = new ComboBox<>("Срок TRACE, мин");
    private final ComboBox<TraceService.TraceWindow> windows = new ComboBox<>("Действующие окна TRACE");
    private final Button start = new Button("Открыть окно TRACE");
    private final Button stop = new Button("Остановить выбранное окно");
    private final Span status = new Span(), health = new Span(), message = new Span();
    private final String operationUser;
    private final Button quick = new Button("TRACE для пользователя на 5 минут");

    TraceActions(Context context, String operationUser, Long sourceId, String snapshotPayload) {
        this.context=context;this.operationUser=operationUser;
        quick.setText("TRACE на 5 минут · "+(operationUser==null?"пользователь операции":operationUser));
        setPadding(false);setSpacing(false);setWidthFull();addClassName("tl-trace-actions");
        user.setValue(operationUser == null || operationUser.isBlank() ? UserContext.defaultInstance().currentUsername() : operationUser);
        user.setClearButtonVisible(true);user.setWidth("230px");
        minutes.setItems(2,5,10);minutes.setValue(5);minutes.setWidth("150px");
        windows.setWidth("min(600px, 100%)");windows.setItemLabelGenerator(w -> label(w.userId())+" · до "+TelemetryUi.formatTime(w.traceUntil())+" МСК");
        all.addValueChangeListener(e->{user.setEnabled(!e.getValue());refreshPermissions();});
        user.addValueChangeListener(e->refreshPermissions());windows.addValueChangeListener(e->refreshPermissions());
        start.addClickListener(e->start(all.getValue()?TraceService.ALL_USERS:user.getValue(),minutes.getValue()==null?5:minutes.getValue()));
        quick.addClickListener(e->start(operationUser,5));
        stop.addClickListener(e->{var selected=windows.getValue();if(selected!=null)act(()->context.trace().stopTrace(selected.userId()),"Окно остановлено: "+label(selected.userId()));});
        var controls=new HorizontalLayout(user,all,minutes,start);controls.setWrap(true);controls.setAlignItems(Alignment.END);
        var active=new HorizontalLayout(windows,stop,new Button("Обновить состояние TRACE",e->refresh()));
        active.setWidthFull();active.setWrap(true);active.setAlignItems(Alignment.END);active.setFlexGrow(1,windows);
        controls.setVisible(!addressed()); active.setVisible(!addressed());
        for(var span:List.of(status,health,message)){span.getElement().setAttribute("role","status");span.getStyle().set("white-space","pre-wrap").set("overflow-wrap","anywhere");}
        add(new Span(addressed() ? "Управление TRACE доступно в карточке сеанса на вкладке «Сейчас в системе»."
                        : "Управление через текущий экземпляр приложения. Межэкземплярная доставка и подтверждения в этом окне не отображаются."),
                new Span("Подробный сбор влияет на производительность. Окно ограничено по времени; открытое окно не подтверждает сохранение трассы."),controls);
        if(operationUser!=null&&!operationUser.isBlank()&&!addressed())add(quick);
        add(active,status,health,message);
        if(sourceId!=null&&context.source()!=null){
            try {
                String saved=context.source().apply(sourceId);
                if(saved!=null && saved.equals(snapshotPayload)) {
                    add(new Span("Экспорт источника подробностей: TRACE №"+sourceId+". При скачивании доступность и права проверяются повторно."),
                            new HorizontalLayout(link(context,sourceId,false),link(context,sourceId,true)));
                } else add(new Span("Источник подробностей не является доступной сохранённой TRACE. Выберите нужное событие TRACE во вкладке «Связанные». Данные открытого снимка остаются доступны."));
            } catch(AccessDeniedException denied){message.setText("Для скачивания TRACE нужны права администратора.");}
            catch(RuntimeException failure){message.setText("Не удалось проверить источник TRACE. Обновите окно операции.");}
        }
        refresh();
    }
    private void start(String target,int duration) {
        if (addressed()) { message.setText("Адресное управление TRACE доступно в карточке сеанса на вкладке «Сейчас в системе»."); return; }
        if(target==null||target.isBlank()){message.setText("Укажите пользователя TRACE.");return;}
        act(()->{if(TraceService.ALL_USERS.equals(target))context.trace().startTraceForAll(duration);else context.trace().startTrace(target,duration);},
                "Окно TRACE открыто: "+label(target)+" · "+duration+" мин. Это не подтверждает сохранение трассы.");
    }
    private void act(Runnable action,String success) {
        if (addressed()) { message.setText("Используйте карточку сеанса на вкладке «Сейчас в системе»: там проверяются адрес, окно и аудит."); return; }
        if(context.trace()==null){message.setText("Управление TRACE недоступно: телеметрия выключена.");return;}
        try{action.run();message.setText(success);}
        catch(TraceService.StartUnavailableException failure){message.setText(unavailable(failure.availability()));}
        catch(AccessDeniedException failure){message.setText("Недостаточно прав для управления этим окном TRACE.");}
        catch(IllegalArgumentException failure){message.setText("Проверьте пользователя и срок окна TRACE.");}
        catch(RuntimeException failure){message.setText("Команда TRACE не выполнена. Проверьте доступность БД и обновите состояние.");}
        refresh();
    }
    void refresh() {
        String selected=windows.getValue()==null?null:windows.getValue().userId();
        try {
            var live=context.trace()==null?List.<TraceService.TraceWindow>of():context.trace().activeTraces();
            windows.setItems(live);if(selected!=null)live.stream().filter(w->selected.equals(w.userId())).findFirst().ifPresent(windows::setValue);
            String why=context.trace()==null?"Запуск TRACE недоступен: телеметрия выключена.":unavailable(context.trace().startAvailability());
            status.setText((why.isBlank()?"Активных окон TRACE: "+live.size():why)+"\n"+live.stream()
                    .sorted(java.util.Comparator.comparing(TraceService.TraceWindow::userId)).map(w->label(w.userId())+" · исходный срок до "+TelemetryUi.formatTime(w.traceUntil())+" МСК")
                    .collect(java.util.stream.Collectors.joining("\n")));
        } catch(RuntimeException failure){windows.clear();windows.setItems(List.of());status.setText("Состояние окон TRACE недоступно.");}
        try {
            String value=context.health()==null?null:context.health().get();
            health.setText(value==null?"Состояние записи TRACE недоступно.":value);
        } catch(RuntimeException failure){health.setText("Состояние записи TRACE недоступно.");}
        refreshPermissions();
    }
    private void refreshPermissions() {
        boolean available=false;
        try{available=context.trace()!=null&&context.trace().startAvailability()==TraceService.StartAvailability.AVAILABLE;}catch(RuntimeException ignored){}
        start.setEnabled(!addressed()&&available&&canControl(all.getValue()?TraceService.ALL_USERS:user.getValue()));
        quick.setEnabled(!addressed()&&available&&canControl(operationUser));
        all.setEnabled(isAdmin());
        stop.setEnabled(!addressed()&&context.trace()!=null&&windows.getValue()!=null&&canControl(windows.getValue().userId()));
        if (addressed()) message.setText("Адресное управление TRACE — в карточке сеанса на вкладке «Сейчас в системе».");
    }
    private boolean addressed() { return context.trace()!=null && context.trace().addressedTracingEnabled(); }
    private static boolean isAdmin(){var a=SecurityContextHolder.getContext().getAuthentication();return authenticated()&&a.getAuthorities().stream().anyMatch(g->"ROLE_ADMIN".equals(g.getAuthority()));}
    private static boolean authenticated(){var a=SecurityContextHolder.getContext().getAuthentication();return a!=null&&a.isAuthenticated()&&!(a instanceof AnonymousAuthenticationToken)&&!"anonymousUser".equals(a.getPrincipal());}
    private static boolean canControl(String user){return user!=null&&!user.isBlank()&&authenticated()&&(isAdmin()||!TraceService.ALL_USERS.equals(user)&&user.equals(UserContext.defaultInstance().currentUsername()));}
    private static String label(String user){return TraceService.ALL_USERS.equals(user)?"Все пользователи":user;}
    static String unavailable(TraceService.StartAvailability availability){return availability==null?"Состояние запуска TRACE недоступно.":switch(availability){
        case AVAILABLE->"";case DATABASE_JOURNAL_DISABLED->"Запуск TRACE недоступен. Запись в журнал БД выключена (ipro.telemetry.db-journal=false).";
        case EVENT_SINK_UNAVAILABLE->"Запуск TRACE недоступен. Приёмник записи событий отключён или работает как заглушка.";
        case DATABASE_TIME_UNAVAILABLE->"Запуск TRACE недоступен. Не удалось получить актуальное время БД.";};}

    static Anchor link(Context context,long id,boolean json){var link=new Anchor();link.setText(json?"Скачать JSON":"Скачать TXT");link.setTarget("_blank");link.getElement().setAttribute("rel","noopener");link.setHref(download(context,id,json));return link;}
    static DownloadHandler download(Context context,long id,boolean json){return event->{
        event.getResponse().setHeader("Cache-Control","no-store");String contents;
        try{contents=context.exporter().apply(id,json);}catch(AccessDeniedException denied){error(event,403,"Для скачивания трассы нужны права администратора.");return;}
        catch(IllegalArgumentException invalid){error(event,422,"Сохранённый JSON трассы повреждён. Попробуйте скачать TXT.");return;}
        catch(RuntimeException unavailable){error(event,503,"Не удалось прочитать TRACE из БД. Повторите скачивание позже.");return;}
        if(contents==null){error(event,404,"Трасса недоступна. Возможно, истёк срок хранения. Обновите список.");return;}
        event.setFileName("trace-"+id+(json?".json":".txt"));event.setContentType(json?"application/json; charset=UTF-8":"text/plain; charset=UTF-8");write(event,contents);
    };}
    private static void error(DownloadEvent event,int status,String message)throws IOException{event.inline();event.getResponse().setStatus(status);event.setContentType("text/plain; charset=UTF-8");write(event,message);}
    private static void write(DownloadEvent event,String text)throws IOException{byte[] bytes=text.getBytes(StandardCharsets.UTF_8);event.setContentLength(bytes.length);event.getOutputStream().write(bytes);}
}
