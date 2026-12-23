package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.data.provider.Query;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class PresenceTraceTest {
    @Test void snapshotAgeDisablesStartingButKeepsExactSessionStopAndNeverKeepsHiddenOrFailedTarget() {
        var session = session(null, null);
        var scope = Scope.session(session.runId(), session.sessionKey(), session.userId());
        var window = new Window(scope, UUID.randomUUID(), NOW.plusSeconds(600), NOW, "operator");
        when(reader.read(any())).thenReturn(snapshot(session)); when(trace.requestedWindows()).thenReturn(List.of(window));
        var panel = new PresencePanel(reader); panel.configureTrace(trace, journal, target -> {}); panel.onShow(); select(panel, session.sessionKey());
        assertThat((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(panel, "canStartTrace")).isTrue();
        org.springframework.test.util.ReflectionTestUtils.setField(panel, "snapshotNanos", System.nanoTime() - Duration.ofMinutes(2).toNanos());
        assertThat((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(panel, "canStartTrace")).isFalse();
        assertThat((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(panel, "canManageTrace")).isTrue();
        panel.sessionFilter("userId").getTextField().setValue("hidden");
        assertThat((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(panel, "canManageTrace")).isFalse();
        panel.sessionFilter("userId").getTextField().clear();
        when(reader.read(any())).thenThrow(new IllegalStateException("offline")); panel.refresh();
        assertThat((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(panel, "canManageTrace")).isFalse();
    }

    @Test void staleCardWithoutSessionWindowCannotManageTraceEvenWhenUserWindowExists() {
        var session = session(null, null);
        when(reader.read(any())).thenReturn(snapshot(session)); when(trace.requestedWindows()).thenReturn(List.of(window()));
        var panel = new PresencePanel(reader); panel.configureTrace(trace, journal, target -> {}); panel.onShow(); select(panel, session.sessionKey());
        org.springframework.test.util.ReflectionTestUtils.setField(panel, "snapshotNanos", System.nanoTime() - Duration.ofMinutes(2).toNanos());
        assertThat((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(panel, "canManageTrace")).isFalse();
    }
    @Test void snapshotClockIncludesRegistryAndTraceReadTime() {
        var session = session(null, null);
        var started = new java.util.concurrent.atomic.AtomicLong();
        when(reader.read(any())).thenAnswer(call -> {
            started.set(System.nanoTime());
            return snapshot(session);
        });
        when(trace.requestedWindows()).thenAnswer(call -> {
            assertThat(System.nanoTime()).isGreaterThan(started.get());
            return List.of();
        });
        var panel = new PresencePanel(reader);
        panel.configureTrace(trace, journal, target -> {});
        panel.onShow();
        long anchor = (Long) org.springframework.test.util.ReflectionTestUtils.getField(panel, "snapshotNanos");
        assertThat(anchor).isLessThanOrEqualTo(started.get());
    }

    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    private final RegistryReader reader = mock(RegistryReader.class);
    private final TraceService trace = mock(TraceService.class);
    private final OperationJournal journal = mock(OperationJournal.class);
    private final RegistryReader.Instance owner = new RegistryReader.Instance(UUID.randomUUID(),"test","DEV","pc",1,8080,"build",1,
            Set.of("SESSION_TRACE"),NOW,NOW,"UP",null,0,0,0,0L,1,0,null);
    @BeforeEach void setup() {
        UI.setCurrent(new UI()); var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context); when(trace.addressedTracingEnabled()).thenReturn(true);
    }
    @AfterEach void cleanup() { UI.setCurrent(null); SecurityContextHolder.clearContext(); }
    @Test void exactWindowAndDeadlineAreRequiredAndOldEvidenceDoesNotConfirmANewRequest() {
        UUID applied=UUID.randomUUID(); var session=session(applied,NOW.plusSeconds(120));
        var old = new Window(Scope.user("alice"),applied,NOW.plusSeconds(120),NOW,"operator");
        assertThat(state(session,Map.of(old.scope().key(),old)).status()).isEqualTo("Применено");
        var changedDeadline=new Window(old.scope(),applied,NOW.plusSeconds(121),NOW,"operator");
        assertThat(state(session,Map.of(old.scope().key(),changedDeadline)).status()).contains("ожидается");
        var next=new Window(old.scope(),UUID.randomUUID(),NOW.plusSeconds(120),NOW,"operator");
        assertThat(state(session,Map.of(next.scope().key(),next)).lookupWindow()).isEqualTo(next.windowId());
        assertThat(state(session,Map.of(next.scope().key(),next)).status()).contains("ожидается");
    }
    @Test void journalIsOnlyCheckedForSelectionOrExplicitRefreshAndPayloadWaitsForOpen() {
        var a=session(null,null); var b=session(null,null); var wanted=window();
        when(reader.read(any())).thenReturn(snapshot(a,b)); when(trace.requestedWindows()).thenReturn(List.of(wanted));
        when(journal.findTrace(any(),eq(wanted.windowId()))).thenReturn(Optional.of(new OperationJournal.SavedTrace(7,NOW,"saved",1d)));
        var opened=new ArrayList<PresenceTracePanel.Target>(); var panel=new PresencePanel(reader); panel.configureTrace(trace,journal,opened::add);
        panel.onShow(); verifyNoInteractions(journal);
        select(panel,a.sessionKey()); verify(journal).findTrace(a.sessionKey(),wanted.windowId());
        var oldOpen=button(panel,"Открыть полученную трассу"); oldOpen.click();
        assertThat(opened).containsExactly(new PresenceTracePanel.Target(a.sessionKey(),wanted.windowId(),7));
        panel.sessionFilter("userId").getTextField().setValue("alice");
        panel.listTabs().setSelectedIndex(1); panel.listTabs().setSelectedIndex(0);
        verify(journal,times(1)).findTrace(any(),any());
        select(panel,b.sessionKey()); oldOpen.click(); assertThat(opened).hasSize(1);
        verify(journal).findTrace(b.sessionKey(),wanted.windowId());
        panel.refresh(); verify(trace,times(2)).requestedWindows(); verify(journal,times(3)).findTrace(any(),any());
        verify(journal,never()).traceDetails(any(),any(),anyLong(),any());
        verify(journal,never()).detailsForEvent(anyLong(),any());
    }
    @Test void failedLookupCanBeRetriedWithoutCallingAbsenceARefusal() {
        var session=session(null,null); var state=new PresenceTraceState(window(),UUID.randomUUID(),"Запрошено","Пользователь");
        when(journal.findTrace(any(),any())).thenThrow(new IllegalStateException("offline")).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new OperationJournal.SavedTrace(8,NOW,"recovered",1d)));
        var panel=new PresenceTracePanel(journal,target -> {}); panel.show(session,state,NOW,1,true);
        assertThat(text(panel)).contains("Ошибка проверки");
        button(panel,"Проверить трассу").click(); assertThat(text(panel)).contains("Пока не найдена","не отказ применения");
        button(panel,"Проверить трассу").click(); assertThat(text(panel)).contains("Получена трасса");
    }
    @Test void responseForAnOldSelectionCannotReplaceTheNewCard() {
        var a=session(null,null); var b=session(null,null); var wanted=window();
        when(reader.read(any())).thenReturn(snapshot(a,b)); when(trace.requestedWindows()).thenReturn(List.of(wanted));
        var panel=new PresencePanel(reader); panel.configureTrace(trace,journal,target -> {}); panel.onShow();
        when(journal.findTrace(b.sessionKey(),wanted.windowId())).thenReturn(Optional.of(new OperationJournal.SavedTrace(2,NOW,"new-selection",1d)));
        when(journal.findTrace(a.sessionKey(),wanted.windowId())).thenAnswer(call -> {
            select(panel,b.sessionKey()); return Optional.of(new OperationJournal.SavedTrace(1,NOW,"stale-selection",1d));
        });
        select(panel,a.sessionKey());
        assertThat(panel.selectionText()).contains(b.sessionKey().toString());
        assertThat(text(panel.details())).contains("new-selection").doesNotContain("stale-selection");
    }
    @Test void missingSettingsDoesNotSearchAnOlderAcknowledgedWindow() {
        var session=session(UUID.randomUUID(),NOW.plusSeconds(120));
        when(reader.read(any())).thenReturn(snapshot(session)); when(trace.requestedWindows()).thenThrow(new IllegalStateException("offline"));
        var panel=new PresencePanel(reader); panel.configureTrace(trace,journal,target -> {}); panel.onShow(); select(panel,session.sessionKey());
        assertThat(text(panel.details())).contains("Настройки TRACE недоступны","Не проверено");
        verifyNoInteractions(journal);
    }
    @Test void traceListNavigationKeepsExactLoginAndRejectsOldHiddenOrUnauthorizedActions() {
        var a=session(null,null); var b=session(null,null);
        when(reader.read(any())).thenReturn(snapshot(a,b)); when(trace.requestedWindows()).thenReturn(List.of());
        var destinations=new ArrayList<SessionTraceTarget>(); var panel=new PresencePanel(reader);
        panel.configureTrace(trace,journal,target -> {}); panel.onSessionTraces(destinations::add); panel.onShow();
        select(panel,a.sessionKey()); var old=button(panel,"Трассы сеанса"); old.click();
        assertThat(destinations).extracting(SessionTraceTarget::sessionKey).containsExactly(a.sessionKey());
        select(panel,b.sessionKey()); old.click(); assertThat(destinations).hasSize(1);
        var current=button(panel,"Трассы сеанса"); current.click();
        assertThat(destinations).extracting(SessionTraceTarget::sessionKey).containsExactly(a.sessionKey(),b.sessionKey());
        panel.sessionFilter("userId").getTextField().setValue("nobody"); current.click(); assertThat(destinations).hasSize(2);
        panel.sessionFilter("userId").getTextField().clear();
        SecurityContextHolder.clearContext(); current.click(); assertThat(destinations).hasSize(2);
        verifyNoInteractions(journal);
    }
    private PresenceTraceState state(RegistryReader.Session session,Map<String,Window> windows) {
        return PresenceTraceState.resolve(session,owner,NOW,Duration.ofSeconds(60),windows,true);
    }
    private Window window() { return new Window(Scope.user("alice"),UUID.randomUUID(),NOW.plusSeconds(120),NOW,"operator"); }
    private RegistryReader.Session session(UUID applied,Instant until) {
        return new RegistryReader.Session(UUID.randomUUID(),owner.runId(),"alice",NOW,null,null,"form",0,null,null,null,"ACTIVE",NOW,null,1,NOW,applied,until,null);
    }
    private RegistryReader.Snapshot snapshot(RegistryReader.Session... sessions) {
        return new RegistryReader.Snapshot(RegistryReader.Availability.AVAILABLE,NOW,RegistryReader.Request.current(),List.of(owner),List.of(sessions));
    }
    private void select(PresencePanel panel,UUID key) {
        panel.sessionGrid().getGrid().select(panel.sessionGrid().getGrid().getDataProvider().fetch(new Query<>())
                .filter(row -> row.value().sessionKey().equals(key)).findFirst().orElseThrow());
    }
    private static Stream<Component> walk(Component component) { return Stream.concat(Stream.of(component),component.getChildren().flatMap(PresenceTraceTest::walk)); }
    private static String text(Component component) { return walk(component).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).collect(java.util.stream.Collectors.joining(" ")); }
    private static Button button(Component component,String label) { return walk(component).filter(Button.class::isInstance).map(Button.class::cast).filter(b -> label.equals(b.getText())).findFirst().orElseThrow(); }
}
