package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.ScopeType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TraceCommandDialogTest {
    private final TraceService service=mock(TraceService.class);
    private final UUID run=UUID.randomUUID(),key=UUID.randomUUID();
    private final RegistryReader.Session session=new RegistryReader.Session(key,run,"alice",Instant.now(),null,null,"form",0,null,null,null,"ACTIVE",Instant.now(),null,1,Instant.now());
    private final AtomicBoolean current=new AtomicBoolean(true);
    private final Runnable refresh=mock(Runnable.class);
    @BeforeEach void setup() { UI.setCurrent(new UI()); when(service.startAvailability()).thenReturn(TraceService.StartAvailability.AVAILABLE); }
    @AfterEach void cleanup() { UI.setCurrent(null); }
    @Test void agedDialogCannotStartOrStopBroaderScopeButCanStopItsExactSessionWindow() {
        var target = Scope.session(run, key, "alice");
        var previous = new TraceService.Window(target, UUID.randomUUID(), Instant.now().plusSeconds(120), Instant.now(), "operator");
        var user = new TraceService.Window(Scope.user("alice"), UUID.randomUUID(), Instant.now().plusSeconds(120), Instant.now(), "operator");
        var fresh = new AtomicBoolean(true);
        var view = new TraceCommandDialog(service, session, Map.of(target.key(), previous, user.scope().key(), user),
                2, 3, current::get, fresh::get, refresh);
        reason(view).setValue("Остановка после сна"); fresh.set(false);
        button(view, "Заменить окно TRACE").click();
        verify(service, never()).changeWindow(any(), any(), any(), any());
        assertThat(button(view, "Заменить окно TRACE").isEnabled()).isFalse();
        assertThat(button(view, "Остановить окно").isEnabled()).isTrue();
        scope(view).setValue(ScopeType.USER); button(view, "Остановить окно").click();
        verify(service, never()).changeWindow(any(), any(), any(), any());
        scope(view).setValue(ScopeType.SESSION);
        when(service.changeWindow(target, previous.windowId(), null, "Остановка после сна"))
                .thenReturn(new TraceService.WindowChange(UUID.randomUUID(), null, true));
        button(view, "Остановить окно").click();
        verify(service).changeWindow(target, previous.windowId(), null, "Остановка после сна");
        assertThat(text(view)).contains("после синхронизации JVM", "другие области могут продолжать TRACE");
    }

    @Test void changedSelectionBlocksEvenStaleSessionStop() {
        var target = Scope.session(run, key, "alice");
        var previous = new TraceService.Window(target, UUID.randomUUID(), Instant.now().plusSeconds(120), Instant.now(), "operator");
        var view = new TraceCommandDialog(service, session, Map.of(target.key(), previous), 2, 3, current::get, () -> false, refresh);
        reason(view).setValue("Остановка"); current.set(false); button(view, "Остановить окно").click();
        verify(service, never()).changeWindow(any(), any(), any(), any());
    }
    @Test void allScopeRequiresExplicitConfirmationAndShowsAffectedCount() {
        var view=view(Map.of()); scope(view).setValue(ScopeType.ALL);
        assertThat(text(view)).contains("вся общая БД","сеансов в снимке: 3","последующие входы");
        reason(view).setValue("Общая диагностика"); button(view,"Включить TRACE").click(); verify(service,never()).changeWindow(any(),any(),any(),any());
        walk(view).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow().setValue(true);
        when(service.changeWindow(Scope.all(),null,5,"Общая диагностика")).thenReturn(new TraceService.WindowChange(UUID.randomUUID(),null,true));
        button(view,"Включить TRACE").click(); verify(service).changeWindow(Scope.all(),null,5,"Общая диагностика"); verify(refresh).run();
    }
    @Test void stopIsBoundToObservedScopeAndWindowAndDoesNotPromiseAllTracingStopped() {
        var target=Scope.session(run,key,"alice"); var old=new TraceService.Window(target,UUID.randomUUID(),Instant.now().plusSeconds(120),Instant.now(),"operator");
        var view=view(Map.of(target.key(),old)); reason(view).setValue("Проверка завершена");
        when(service.changeWindow(target,old.windowId(),null,"Проверка завершена")).thenReturn(new TraceService.WindowChange(UUID.randomUUID(),null,true));
        button(view,"Остановить окно").click(); verify(service).changeWindow(target,old.windowId(),null,"Проверка завершена");
        assertThat(text(view)).contains("другие области могут продолжать TRACE");
        button(view,"Остановить окно").click(); verify(service,times(1)).changeWindow(any(),any(),any(),any());
    }
    @Test void changedSelectionOrSnapshotPreventsCommandsAndReasonAndDurationAreRequired() {
        var view=view(Map.of()); button(view,"Включить TRACE").click();
        assertThat(reason(view).isInvalid()).isTrue(); reason(view).setValue("Проверка");
        var minutes=walk(view).filter(IntegerField.class::isInstance).map(IntegerField.class::cast).findFirst().orElseThrow();
        minutes.setValue(61); button(view,"Включить TRACE").click(); assertThat(minutes.isInvalid()).isTrue();
        minutes.setValue(5); current.set(false); button(view,"Включить TRACE").click();
        verify(service,never()).changeWindow(any(),any(),any(),any()); assertThat(text(view)).contains("снимок изменился");
    }
    @Test void postEffectAuditFailureIsVisibleAndCannotCauseAutomaticRepeat() {
        var view=view(Map.of()); reason(view).setValue("Причина");
        when(service.changeWindow(any(),isNull(),eq(5),eq("Причина"))).thenReturn(new TraceService.WindowChange(UUID.randomUUID(),null,false));
        button(view,"Включить TRACE").click();
        assertThat(text(view)).contains("окно изменено, аудит команды подтверждён не полностью","Не повторяйте команду");
        button(view,"Включить TRACE").click(); verify(service,times(1)).changeWindow(any(),any(),any(),any());
    }
    @Test void recordingUnavailableDisablesStartAndRequestAuditFailureDoesNotClaimSuccess() {
        when(service.startAvailability()).thenReturn(TraceService.StartAvailability.EVENT_SINK_UNAVAILABLE);
        var view=view(Map.of()); assertThat(button(view,"Включить TRACE").isEnabled()).isFalse();
        when(service.startAvailability()).thenReturn(TraceService.StartAvailability.AVAILABLE);
        var retry=view(Map.of()); reason(retry).setValue("Причина");
        when(service.changeWindow(any(),any(),any(),any())).thenThrow(new TraceService.AuditUnavailableException());
        button(retry,"Включить TRACE").click(); assertThat(text(retry)).contains("Изменение окна не выполнялось"); verifyNoInteractions(refresh);
    }
    @Test void staleWindowConflictCannotBeRetriedAgainstANewerGeneration() {
        var target=Scope.session(run,key,"alice"); var old=new TraceService.Window(target,UUID.randomUUID(),Instant.now().plusSeconds(120),Instant.now(),"operator");
        var view=view(Map.of(target.key(),old)); reason(view).setValue("Остановка");
        when(service.changeWindow(target,old.windowId(),null,"Остановка")).thenThrow(new TraceService.WindowConflictException());
        button(view,"Остановить окно").click(); button(view,"Остановить окно").click();
        verify(service,times(1)).changeWindow(target,old.windowId(),null,"Остановка"); verify(refresh).run();
        assertThat(text(view)).contains("Новое окно не затронуто"); assertThat(scope(view).isEnabled()).isFalse();
    }
    @Test void losingAdministratorRightsAfterOpeningDisablesFurtherCommands() {
        var view=view(Map.of()); reason(view).setValue("Проверка прав");
        when(service.changeWindow(any(),any(),any(),any())).thenThrow(new org.springframework.security.access.AccessDeniedException("test"));
        button(view,"Включить TRACE").click(); button(view,"Включить TRACE").click();
        verify(service,times(1)).changeWindow(any(),any(),any(),any());
        assertThat(text(view)).contains("нужны права администратора"); assertThat(scope(view).isEnabled()).isFalse();
    }
    @Test void sessionTraceLinkSurvivesCompletedAllCommandAndUsesCapturedSession() {
        var view=view(Map.of()); var navigate=mock(Runnable.class);
        view.onSessionTraces(() -> true,navigate); scope(view).setValue(ScopeType.ALL);
        walk(view).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow().setValue(true);
        reason(view).setValue("Общий сбор"); var request=UUID.randomUUID();
        when(service.changeWindow(Scope.all(),null,5,"Общий сбор")).thenReturn(new TraceService.WindowChange(request,null,true));
        doAnswer(call -> { current.set(false); return null; }).when(refresh).run();
        button(view,"Включить TRACE").click();
        var link=walk(view).filter(Button.class::isInstance).map(Button.class::cast).filter(b -> "Трассы сеанса".equals(b.getText())).findFirst().orElseThrow();
        assertThat(link.isEnabled()).isTrue(); link.click(); verify(navigate).run();
        assertThat(walk(view).filter(com.vaadin.flow.component.details.Details.class::isInstance)
                .map(com.vaadin.flow.component.details.Details.class::cast)).allMatch(details -> !details.isOpened());
        assertThat(walk(view).filter(Span.class::isInstance).map(Span.class::cast).filter(span -> span.getElement().getAttribute("role") != null)
                .map(Span::getText)).noneMatch(value -> value.contains(request.toString()));
    }
    private TraceCommandDialog view(Map<String,TraceService.Window> windows) { return new TraceCommandDialog(service,session,windows,2,3,current::get,refresh); }
    @SuppressWarnings("unchecked") private Select<ScopeType> scope(Component view) { return (Select<ScopeType>)walk(view).filter(Select.class::isInstance).findFirst().orElseThrow(); }
    private TextArea reason(Component view) { return walk(view).filter(TextArea.class::isInstance).map(TextArea.class::cast).findFirst().orElseThrow(); }
    private static Stream<Component> walk(Component c) { return Stream.concat(Stream.of(c),c.getChildren().flatMap(TraceCommandDialogTest::walk)); }
    private Button button(Component view,String label) {
        return ((TraceCommandDialog)view).getFooter().getElement().getChildren().flatMap(element -> element.getComponent().stream())
                .filter(Button.class::isInstance).map(Button.class::cast).filter(b -> label.equals(b.getText())).findFirst().orElseThrow();
    }
    private String text(Component view) { return walk(view).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).collect(java.util.stream.Collectors.joining(" ")); }
}
