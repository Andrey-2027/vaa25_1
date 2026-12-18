package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.time.Clock;
import java.util.Map;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** A scoped instance of the existing TRACE viewer. No shared UI poll interval or background JDBC job. */
final class SessionTracesPanel extends VerticalLayout {
    private final TracePanel traces;
    private final DiagnosticsState state;
    private final DiagnosticsHeader period;
    private final Checkbox auto = new Checkbox("Авто · 5 с",true);
    private final Span status=new Span();
    private final Clock clock;
    private boolean active, refreshing;
    SessionTracesPanel(SessionTraceTarget target,JournalQueryService journal,JournalSearchService search,TraceService service,
                       OperationJournal operations,int n1Threshold,DiagnosticsState.Period initial,Runnable back,Runnable all) {
        this(target,journal,search,service,operations,n1Threshold,initial,back,all,Clock.systemUTC());
    }
    SessionTracesPanel(SessionTraceTarget target,JournalQueryService journal,JournalSearchService search,TraceService service,
                       OperationJournal operations,int n1Threshold,DiagnosticsState.Period initial,Runnable back,Runnable all,Clock clock) {
        this.clock=clock; state=new DiagnosticsState(clock); state.period(initial);
        setSizeFull(); setPadding(false); setSpacing(false);addClassName("tl-session-traces");
        traces=new TracePanel(journal,search,service,operations); traces.setN1Threshold(n1Threshold); traces.setState(state); traces.sessionTarget(target);
        traces.setPeriod(initial.from(),initial.to(),null);
        period=new DiagnosticsHeader(state,value -> {traces.refreshPreservingPosition(value.from(),value.to());status.setText("");},clock);
        auto.setTooltipText("Обновлять завершённые и сохранённые трассы каждые 5 секунд");
        auto.setAriaLabel("Автообновление трасс каждые 5 секунд");period.compactSessionTraces(auto);
        var title=new Span("Трассы сеанса · "+target.user()+(target.computer()==null||target.computer().isBlank()?"":" · "+target.computer())
                +(target.loginAt()==null?" · время входа неизвестно":" · вход "+java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(TelemetryUi.ZONE).format(target.loginAt())));
        title.addClassName("tl-session-traces-title");title.getElement().setAttribute("title",target.label());
        var backButton=new Button("К сеансу",event -> back.run());
        var allButton=new Button("Показать все трассы",event -> all.run());
        for(var button:java.util.List.of(backButton,allButton))button.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
        var navigation=new HorizontalLayout(backButton,allButton);navigation.setSpacing(false);navigation.addClassName("tl-session-traces-navigation");
        var toolbar=new HorizontalLayout(title,navigation);toolbar.setSpacing(false);toolbar.addClassName("tl-session-traces-heading");
        toolbar.setWidthFull();toolbar.setWrap(true);toolbar.setAlignItems(Alignment.CENTER);
        status.getElement().setAttribute("role","status");status.addClassName("tl-session-traces-status");
        var technical=PresenceDetails.technical(Map.of("Ключ сеанса",target.sessionKey().toString(),"Запуск JVM",target.runId().toString()));
        add(toolbar,period,status,traces,technical); setFlexGrow(1,traces);
        auto.addValueChangeListener(event -> getElement().setProperty("traceAutoRefresh",event.getValue()));
        getElement().setProperty("traceAutoRefresh",true); getElement().setProperty("traceViewActive",false);
        getElement().addEventListener("session-traces-refresh",event -> {
            try { refreshAutomatically(); }
            finally { getElement().executeJs("this.__traceRefreshPending=false;"); }
        });
        addAttachListener(event -> getElement().executeJs("""
                if(this.__traceRefreshTimer)return;
                const tick=()=>{
                  if(!this.isConnected){delete this.__traceRefreshTimer;return;}
                  if(this.traceAutoRefresh&&this.traceViewActive&&document.visibilityState==='visible'
                     &&this.getClientRects().length&&!document.querySelector('vaadin-dialog[opened]')&&!this.__traceRefreshPending){
                    this.__traceRefreshPending=true;this.dispatchEvent(new CustomEvent('session-traces-refresh'));
                  }
                  this.__traceRefreshTimer=setTimeout(tick,5000);
                };this.__traceRefreshTimer=setTimeout(tick,5000);
                """));
        addDetachListener(event -> { active=false; });
    }
    void active(boolean value) { active=value; getElement().setProperty("traceViewActive",value); }
    void refreshAutomatically() {
        if (!active || !isAttached() || !auto.getValue() || refreshing || traces.detailsOpen()) return;
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
                || auth.getAuthorities().stream().noneMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()))) {
            auto.setValue(false); status.setText("Для просмотра трасс нужны права администратора."); return;
        }
        refreshing=true;
        try {
            var current=state.period();
            if (current.preset() != DiagnosticsState.Preset.CUSTOM) {
                current=DiagnosticsState.Period.capture(current.preset(),null,null,clock); state.period(current);
            }
            traces.refreshPreservingPosition(current.from(),current.to()); period.syncPeriod();
            status.setText("");
        } catch (RuntimeException failure) {
            status.setText("Не удалось обновить трассы. Сохранённые сведения оставлены; повторите обновление.");
        } finally { refreshing=false; }
    }
    Runnable returnPoint() { return traces.returnPoint(); }
}
