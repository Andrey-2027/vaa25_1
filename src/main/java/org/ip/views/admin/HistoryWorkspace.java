package org.ip.views.admin;

import java.util.function.Consumer;
import java.util.List;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.form.spi.WorkspaceGateway;

/** Independent list and record-lane components retain their controls and saved details in place. */
@com.vaadin.flow.component.dependency.CssImport("./styles/telemetry-grid.css")
final class HistoryWorkspace extends VerticalLayout {
    private final FieldHistory history;
    private final HistoryLabels labels;
    private final HistoryNavigation navigation;
    private final HistoryPanel general;
    private HistoryPanel lane;
    private boolean recordContext;
    private final VerticalLayout timeline=new VerticalLayout();
    private final Span message=new Span();
    private final DatePicker from=date("С"),to=date("По");
    private Runnable back=()->{},pendingRecordReturn;
    private WorkspaceGateway workspace;
    private String recordReturnEntry;
    private Consumer<Boolean> onMode=value->{};
    private static DatePicker date(String label){
        var picker=new DatePicker();picker.setAriaLabel(label);picker.setLocale(java.util.Locale.forLanguageTag("ru-RU"));picker.setPlaceholder("дд.мм.гггг");
        picker.setI18n(new DatePicker.DatePickerI18n().setDateFormat("dd.MM.yyyy").setFirstDayOfWeek(1)
            .setMonthNames(List.of("Январь","Февраль","Март","Апрель","Май","Июнь","Июль","Август","Сентябрь","Октябрь","Ноябрь","Декабрь"))
            .setWeekdays(List.of("Воскресенье","Понедельник","Вторник","Среда","Четверг","Пятница","Суббота"))
            .setWeekdaysShort(List.of("Вс","Пн","Вт","Ср","Чт","Пт","Сб")).setToday("Сегодня").setCancel("Отмена")
            .setBadInputErrorMessage("Введите дату в формате дд.мм.гггг"));return picker;
    }
    HistoryWorkspace(FieldHistory history,DiagnosticsState state,HistoryLabels labels,HistoryNavigation navigation){
        this.history=history;this.labels=labels;this.navigation=navigation;
        setSizeFull();setPadding(false);setSpacing(false);addClassName("tl-history-workspace");timeline.addClassName("tl-history-timeline");timeline.setSizeFull();timeline.setPadding(false);timeline.setSpacing(false);timeline.setVisible(false);
        general=new HistoryPanel(history,state,labels);wire(general);add(general,timeline);setFlexGrow(1,general,timeline);
        addAttachListener(e->{if(pendingRecordReturn!=null){var restore=pendingRecordReturn;pendingRecordReturn=null;restore.run();}});
    }
    private void wire(HistoryPanel panel){panel.navigation(this::openTimeline,navigation::operation,(row,restore)->{
        recordReturnEntry=workspace==null?null:workspace.activeEntryId();
        pendingRecordReturn=restore;String refusal=navigation.record(row);if(!refusal.isEmpty()){pendingRecordReturn=null;recordReturnEntry=null;panel.showNotice(refusal);}
    });}
    void bindWorkspace(WorkspaceGateway workspace){
        this.workspace=workspace;var weak=new java.lang.ref.WeakReference<>(this);
        workspace.addActiveEntryListener(entry->{var owner=weak.get();if(owner!=null&&entry!=null&&entry.equals(owner.recordReturnEntry))owner.onShow();});
    }
    void onMode(Consumer<Boolean> action){onMode=action;}
    void refresh(){general.refresh();}
    Runnable returnPoint(){return (timeline.isVisible()?lane:general).returnPoint();}
    void onShow(){if(pendingRecordReturn!=null){var restore=pendingRecordReturn;pendingRecordReturn=null;recordReturnEntry=null;restore.run();}onMode.accept(timeline.isVisible());}
    void openTimeline(FieldHistory.Row row){
        openTimeline(new DiagnosticsState.HistoryRecord(row.entity(),row.entityId()),row,false);
    }
    /** Contextual entry has a real record key even when no events survived retention. */
    void openRecord(DiagnosticsState.HistoryRecord key){openTimeline(key,null,true);}
    private void openTimeline(DiagnosticsState.HistoryRecord key,FieldHistory.Row initial,boolean context){
        if(key==null||key.entity()==null||key.entity().isBlank()||key.id()==null||key.id().isBlank())
            throw new IllegalArgumentException("History requires an exact record key");
        recordContext=context;back=general.returnPoint();timeline.removeAll();from.clear();to.clear();message.setText("");message.setVisible(false);
        lane=new HistoryPanel(history,new DiagnosticsState(),labels);wire(lane);lane.scope(key);lane.allowRecordOpening(!context);
        var backButton=new Button("← К списку изменений",e->closeTimeline());
        backButton.setVisible(!context);
        var title=new Span(initial==null?labels.entity(key.entity())+" #"+key.id():HistoryPanel.recordLabel(initial));title.addClassName("tl-history-caption");
        var entire=new Button("Очистить период",e->{from.clear();to.clear();message.setVisible(false);lane.period(null,null);});
        var apply=new Button("Применить",e->{
            if(from.isEmpty()||to.isEmpty()||to.getValue().isBefore(from.getValue())){message.setText("Укажите корректные даты периода ленты.");message.setVisible(true);return;}
            message.setVisible(false);lane.period(from.getValue().atStartOfDay(TelemetryUi.ZONE).toInstant(),to.getValue().plusDays(1).atStartOfDay(TelemetryUi.ZONE).toInstant());
        });
        var dates=new HorizontalLayout(dateField("С",from),dateField("По",to),apply,entire);dates.setAlignItems(Alignment.CENTER);dates.setWrap(true);dates.addClassName("tl-history-period");
        for(var button:List.of(apply,entire))button.addThemeVariants(com.vaadin.flow.component.button.ButtonVariant.LUMO_SMALL,com.vaadin.flow.component.button.ButtonVariant.LUMO_TERTIARY);
        from.setWidth("140px");to.setWidth("140px");lane.periodActions(dates);
        title.setVisible(!context);timeline.add(backButton,title,dates,message,lane);timeline.setFlexGrow(1,lane);
        general.setVisible(false);timeline.setVisible(true);onMode.accept(true);
        if(initial!=null)lane.grid().select(initial);
        else selectFirst();
    }
    private void selectFirst(){
        try{
            var rows=history.fetch(lane.adapter().filter(),org.springframework.data.domain.PageRequest.of(0,1,lane.adapter().sorting()));
            if(!rows.isEmpty())lane.grid().select(rows.getFirst());
        }catch(RuntimeException failure){
            lane.showNotice(failure instanceof org.springframework.security.access.AccessDeniedException
                ?"Недостаточно прав для просмотра истории.":"Не удалось загрузить историю. Повторите обновление.");
        }
    }
    private static HorizontalLayout dateField(String label,DatePicker picker){
        var field=new HorizontalLayout(new Span(label),picker);field.setSpacing(false);field.setAlignItems(Alignment.CENTER);
        field.addClassName("tl-history-period-field");return field;
    }
    void closeTimeline(){if(recordContext)return;timeline.setVisible(false);general.setVisible(true);back.run();onMode.accept(false);}
    HistoryPanel general(){return general;}HistoryPanel lane(){return lane;}
}
