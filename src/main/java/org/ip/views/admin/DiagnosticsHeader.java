package org.ip.views.admin;

import java.time.Clock;
import java.util.function.Consumer;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;

final class DiagnosticsHeader extends HorizontalLayout {
    private final ComboBox<DiagnosticsState.Preset> preset=new ComboBox<>("Период (МСК)");
    private final DatePicker from=new DatePicker("С"), to=new DatePicker("По");
    private final TextField exact=new TextField("Код / operationId / Trace ID");
    private final Span updated=new Span(), error=new Span();
    private Consumer<String> search;
    private final Button find=new Button("Найти операцию");
    private final Button refresh=new Button("Обновить");
    private final DiagnosticsState state;
    private boolean restoring, sessionCompact;
    DiagnosticsHeader(DiagnosticsState state, Consumer<DiagnosticsState.Period> onRefresh){this(state,onRefresh,Clock.systemUTC());}
    DiagnosticsHeader(DiagnosticsState state,Consumer<DiagnosticsState.Period> onRefresh,Clock clock){
        this.state=state;
        setWidthFull();setWrap(true);setAlignItems(Alignment.END);
        preset.setItems(DiagnosticsState.Preset.values());preset.setItemLabelGenerator(p->switch(p){
            case TODAY->"Сегодня";case DAYS7->"7 дней";case DAYS30->"30 дней";case CUSTOM->"Свои даты";});
        preset.setValue(state.period().preset());preset.setWidth("170px");
        from.setValue(state.period().from().atZone(TelemetryUi.ZONE).toLocalDate());
        to.setValue((state.period().preset()==DiagnosticsState.Preset.CUSTOM?state.period().to().minusNanos(1):state.period().to()).atZone(TelemetryUi.ZONE).toLocalDate());
        from.setVisible(state.period().preset()==DiagnosticsState.Preset.CUSTOM);to.setVisible(from.isVisible());from.setWidth("150px");to.setWidth("150px");
        exact.setWidth("300px");exact.setClearButtonVisible(true);exact.setValueChangeMode(ValueChangeMode.LAZY);
        exact.setTooltipText("Точное совпадение в выбранном периоде");
        error.getStyle().set("color","var(--lumo-error-text-color)");
        Runnable apply=()->{
            if(restoring)return;
            final DiagnosticsState.Period period;
            try {
                period=DiagnosticsState.Period.capture(preset.getValue(),from.getValue(),to.getValue(),clock);
            }catch(IllegalArgumentException invalid){error.setText(invalid.getMessage());return;}
            state.period(period);if(search==null)state.exactId(exact.getValue());error.setText("");
            updateSnapshot();onRefresh.accept(period);
        };
        preset.addValueChangeListener(e->{if(e.getValue()==null)return;
            boolean custom=e.getValue()==DiagnosticsState.Preset.CUSTOM;from.setVisible(custom);to.setVisible(custom);apply.run();});
        from.addValueChangeListener(e->apply.run());to.addValueChangeListener(e->apply.run());
        exact.addValueChangeListener(e->{if(search==null){state.exactId(e.getValue());onRefresh.accept(state.period());}else state.searchText(e.getValue());});
        find.addClickListener(e->search());exact.addKeyPressListener(com.vaadin.flow.component.Key.ENTER,e->search());find.setVisible(false);
        updated.setText("Выборка на "+TelemetryUi.formatTime(state.period().refreshedAt())+" МСК");
        refresh.addClickListener(e->apply.run());
        add(preset,from,to,refresh,exact,find,updated,error);
    }
    void onSearch(Consumer<String> handler){search=handler;find.setVisible(true);exact.setValueChangeMode(ValueChangeMode.EAGER);exact.setValue(state.searchText());
        exact.setTooltipText(null);}
    void compactPeriodOnly(){
        addClassName("tl-journal-period");exact.setVisible(false);find.setVisible(false);
        preset.setLabel(null);preset.setAriaLabel("Период журнала (МСК)");
        from.setLabel(null);from.setAriaLabel("С (МСК)");from.setPlaceholder("С (МСК)");
        to.setLabel(null);to.setAriaLabel("По включительно (МСК)");to.setPlaceholder("По (МСК)");
        updated.setText("Снимок: "+TelemetryUi.formatTime(state.period().refreshedAt())+" МСК");
    }
    void compactSessionTraces(Component auto){
        compactPeriodOnly();sessionCompact=true;addClassName("tl-session-traces-controls");
        setAlignItems(Alignment.CENTER);preset.setWidth("130px");preset.setAriaLabel("Период трасс сеанса (МСК)");
        refresh.setText("");refresh.setIcon(VaadinIcon.REFRESH.create());
        refresh.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY,ButtonVariant.LUMO_ICON);
        refresh.setAriaLabel("Обновить трассы");refresh.setTooltipText("Обновить трассы");
        addComponentAtIndex(indexOf(refresh)+1,auto);updated.addClassName("tl-session-traces-updated");updateSnapshot();
    }
    private void updateSnapshot(){
        var at=state.period().refreshedAt();
        updated.setText(sessionCompact?"Обновлено: "+java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss").withZone(TelemetryUi.ZONE).format(at)
                :"Выборка на "+TelemetryUi.formatTime(at)+" МСК");
        if(sessionCompact)updated.getElement().setAttribute("title","Выборка на "+TelemetryUi.formatTime(at)+" МСК");
    }
    void syncPeriod(){restoring=true;try{var p=state.period();preset.setValue(p.preset());from.setValue(p.from().atZone(TelemetryUi.ZONE).toLocalDate());to.setValue((p.preset()==DiagnosticsState.Preset.CUSTOM?p.to().minusNanos(1):p.to()).atZone(TelemetryUi.ZONE).toLocalDate());from.setVisible(p.preset()==DiagnosticsState.Preset.CUSTOM);to.setVisible(from.isVisible());updateSnapshot();}finally{restoring=false;}}
    private void search(){if(search==null)return;state.searchText(exact.getValue());if(state.searchText().isBlank()){error.setText("Введите код случая, operationId или Trace ID.");return;}error.setText("");search.accept(state.searchText());}
}
