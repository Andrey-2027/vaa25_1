package org.ip.views.admin;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.server.VaadinResponse;
import com.vaadin.flow.server.streams.DownloadEvent;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.core.JournalQueryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TraceActionsTest {
    @Test void addressedProtocolCannotBeControlledThroughUnauditedLegacyButtons() {
        when(trace.addressedTracingEnabled()).thenReturn(true);
        var view=new TraceActions(TracePanel.actionsContext(journal,trace),"alice",null,null);
        assertThat(button(view,"Открыть окно TRACE").isEnabled()).isFalse();
        button(view,"Открыть окно TRACE").click();
        verify(trace,never()).startTrace(anyString(),anyInt()); verify(trace,never()).startTraceForAll(anyInt());
        assertThat(spans(view)).anyMatch(value -> value.contains("Сейчас в системе"));
    }
    private final TraceService trace=mock(TraceService.class);
    private final JournalQueryService journal=mock(JournalQueryService.class);
    private com.vaadin.flow.component.UI ui;
    @BeforeEach void admin(){
        authenticate("operator",true);when(trace.startAvailability()).thenReturn(TraceService.StartAvailability.AVAILABLE);
        var session=mock(com.vaadin.flow.server.VaadinSession.class);when(session.hasLock()).thenReturn(true);
        when(session.getState()).thenReturn(com.vaadin.flow.server.VaadinSessionState.OPEN);
        when(session.getResourceRegistry()).thenReturn(new com.vaadin.flow.server.StreamResourceRegistry(session));
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class,RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        ui=new com.vaadin.flow.component.UI();ui.getInternals().setSession(session);
        com.vaadin.flow.server.VaadinSession.setCurrent(session);com.vaadin.flow.component.UI.setCurrent(ui);
    }
    @AfterEach void clear(){SecurityContextHolder.clearContext();com.vaadin.flow.component.UI.setCurrent(null);com.vaadin.flow.server.VaadinSession.setCurrent(null);ui=null;}
    @Test void selectedUserAllAndQuickUseTheSameServiceAndExposeNoFalseRecordingSuccess(){
        var view=new TraceActions(TracePanel.actionsContext(journal,trace),"alice",null,null);
        button(view,"Открыть окно TRACE").click();verify(trace).startTrace("alice",5);
        walk(view).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow().setValue(true);
        button(view,"Открыть окно TRACE").click();verify(trace).startTraceForAll(5);
        button(view,"TRACE на 5 минут · alice").click();verify(trace,times(2)).startTrace("alice",5);
        assertThat(spans(view)).anyMatch(s->s.contains("не подтверждает сохранение трассы"));
        assertThat(walk(view).filter(ComboBox.class::isInstance).map(ComboBox.class::cast)
                .filter(c->c.getLabel().equals("Срок TRACE, мин")).findFirst().orElseThrow().getListDataView().getItems().toList()).containsExactly(2,5,10);
    }
    @Test @SuppressWarnings("unchecked") void originalDeadlineAndStopRemainAvailableWhenRecordingIsUnavailable(){
        var window=new TraceService.TraceWindow("alice",Instant.parse("2026-11-30T09:10:00Z"));
        when(trace.activeTraces()).thenReturn(List.of(window));when(trace.startAvailability()).thenReturn(TraceService.StartAvailability.EVENT_SINK_UNAVAILABLE);
        var view=new TraceActions(TracePanel.actionsContext(journal,trace),"alice",null,null);
        var windows=(ComboBox<TraceService.TraceWindow>)walk(view).filter(ComboBox.class::isInstance).map(ComboBox.class::cast).filter(c->c.getLabel().equals("Действующие окна TRACE")).findFirst().orElseThrow();
        windows.setValue(window);assertThat(button(view,"Открыть окно TRACE").isEnabled()).isFalse();
        assertThat(button(view,"Остановить выбранное окно").isEnabled()).isTrue();button(view,"Остановить выбранное окно").click();
        verify(trace).stopTrace("alice");assertThat(spans(view)).anyMatch(s->s.contains("30.11.2026 12:10:00.000")&&s.contains("исходный срок"));
    }
    @Test void buttonsRestrictOtherUsersAndTheServerRejectionAfterSelectionIsExplained(){
        authenticate("alice",false);var view=new TraceActions(TracePanel.actionsContext(journal,trace),"bob",null,null);
        assertThat(button(view,"Открыть окно TRACE").isEnabled()).isFalse();
        walk(view).filter(TextField.class::isInstance).map(TextField.class::cast).findFirst().orElseThrow().setValue("alice");
        doThrow(new AccessDeniedException("revoked")).when(trace).startTrace("alice",5);
        button(view,"Открыть окно TRACE").click();assertThat(spans(view)).contains("Недостаточно прав для управления этим окном TRACE.");
    }
    @Test void exportIsBoundToTheSourceAndNeverFallsBackToAnotherEvent(){
        when(journal.tracePayloadById(9)).thenReturn("{source}");
        var view=new TraceActions(TracePanel.actionsContext(journal,trace),"alice",9L,"{source}");
        assertThat(walk(view).filter(Anchor.class::isInstance)).hasSize(2);
        var mismatch=new TraceActions(TracePanel.actionsContext(journal,trace),"alice",9L,"{other}");
        assertThat(walk(mismatch).filter(Anchor.class::isInstance)).isEmpty();
        assertThat(spans(mismatch)).anyMatch(s->s.contains("Выберите нужное событие TRACE"));
        verify(journal,times(2)).tracePayloadById(9);verify(journal,never()).payloadById(anyLong());
    }
    @Test void downloadRechecksAccessAndRetentionAndKeepsTheSourceBytes()throws Exception{
        var event=mock(DownloadEvent.class);var response=mock(VaadinResponse.class);var bytes=new ByteArrayOutputStream();
        when(event.getResponse()).thenReturn(response);when(event.getOutputStream()).thenReturn(bytes);
        when(journal.exportTrace(9,true)).thenReturn("{\r\n\"sql\":\"сырой SQL\"}",null).thenThrow(new AccessDeniedException("denied"));
        var handler=TraceActions.download(TracePanel.actionsContext(journal,trace),9,true);handler.handleDownloadRequest(event);
        assertThat(bytes.toString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("{\r\n\"sql\":\"сырой SQL\"}");
        verify(event).setFileName("trace-9.json");verify(response).setHeader("Cache-Control","no-store");
        bytes.reset();handler.handleDownloadRequest(event);verify(response).setStatus(404);
        assertThat(bytes.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("истёк срок хранения");
        bytes.reset();handler.handleDownloadRequest(event);verify(response).setStatus(403);
    }
    @Test void invalidJsonAndDatabaseFailureReturnExplicitHttpErrors()throws Exception{
        var event=mock(DownloadEvent.class);var response=mock(VaadinResponse.class);when(event.getResponse()).thenReturn(response);when(event.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        when(journal.exportTrace(9,true)).thenThrow(new IllegalArgumentException("invalid"),new IllegalStateException("offline"));
        TraceActions.download(TracePanel.actionsContext(journal,trace),9,true).handleDownloadRequest(event);verify(response).setStatus(422);
        TraceActions.download(TracePanel.actionsContext(journal,trace),9,true).handleDownloadRequest(event);verify(response).setStatus(503);
    }
    private static void authenticate(String user,boolean admin){var c=SecurityContextHolder.createEmptyContext();c.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user,null,List.of(new SimpleGrantedAuthority(admin?"ROLE_ADMIN":"ROLE_USER"))));SecurityContextHolder.setContext(c);}
    private static Stream<Component> walk(Component c){return Stream.concat(Stream.of(c),c.getChildren().flatMap(TraceActionsTest::walk));}
    private static List<String> spans(Component c){return walk(c).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).toList();}
    private static Button button(Component c,String text){return walk(c).filter(Button.class::isInstance).map(Button.class::cast).filter(b->b.getText().equals(text)).findFirst().orElseThrow();}
}
