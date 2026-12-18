package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.textfield.TextArea;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class SessionTerminationDialogTest {
    static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");
    final SessionTerminationService service = mock(SessionTerminationService.class);
    final AtomicBoolean current = new AtomicBoolean(true);
    final Runnable refreshed = mock(Runnable.class);
    final RegistryReader.Instance owner = PresenceDetailsTest.instance(NOW, 0, Set.of("SESSION_TERMINATION"));
    final RegistryReader.Session session = new RegistryReader.Session(UUID.randomUUID(), owner.runId(), "alice", NOW, null, null, null, 0, null, null, null, "ACTIVE", NOW, null, 1, NOW);
    final Target target = new Target(owner.runId(), session.sessionKey(), "alice");
    final SessionTerminationPanel.Request state = new SessionTerminationPanel.Request();
    SessionKeys.Scope actor;
    @BeforeEach void setup() { UI.setCurrent(new UI()); authenticate(true); actor = SessionKeys.bind(UUID.randomUUID()); when(service.enabled()).thenReturn(true); when(service.inspect(any())).thenReturn(Optional.empty()); }
    @AfterEach void cleanup() { actor.close(); UI.setCurrent(null); SecurityContextHolder.clearContext(); }
    static void authenticate(boolean admin) { var context = SecurityContextHolder.createEmptyContext(); context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", null, admin ? List.of(new SimpleGrantedAuthority("ROLE_ADMIN")) : List.of())); SecurityContextHolder.setContext(context); }
    SessionTerminationDialog view() { return new SessionTerminationDialog(service, target, session, owner, state, current::get,
            () -> SessionTerminationPanel.inspect(service, target, state), refreshed); }
    Command command(State value, String code, String message) { return new Command(state.id, 1, target, "operator", null, "причина", NOW, NOW.plusSeconds(180), value, value == State.PENDING ? null : NOW, "REVOKED".equals(code) ? NOW : null, code, message); }
    Inspection inspection(Command command, String physical, Instant time) { return new Inspection(command, physical == null ? null : new SessionStatus(physical, NOW, NOW, null, null), time); }
    @Test void requiresReasonThenSendsOnceAndDoesNotOfferDurationOrExposeGuidsOutsideTechnicalDetails() {
        var view = view(); button(view, "Завершить сеанс").click(); assertThat(reason(view).isInvalid()).isTrue();
        reason(view).setValue("причина"); when(service.request(state.id, target, "причина")).thenReturn(command(State.PENDING, null, null));
        when(service.inspect(state.id)).thenReturn(Optional.of(inspection(command(State.PENDING, null, null), "ACTIVE", NOW)));
        button(view, "Завершить сеанс").click(); button(view, "Повторить отправку").click();
        verify(service, times(1)).request(state.id, target, "причина"); assertThat(reason(view).isReadOnly()).isTrue();
        assertThat(walk(view).filter(com.vaadin.flow.component.textfield.IntegerField.class::isInstance)).isEmpty();
        assertThat(text(view)).contains("Ожидает исполнения владельцем", "Несохранённые данные формы");
        assertThat(walk(view).filter(com.vaadin.flow.component.details.Details.class::isInstance).map(com.vaadin.flow.component.details.Details.class::cast)).allMatch(details -> !details.isOpened());
    }
    @Test void ownCurrentSessionRequiresExplicitConfirmationRecheckedAtSendTime() {
        actor.close(); actor = SessionKeys.bind(session.sessionKey()); var view = view(); reason(view).setValue("причина");
        button(view, "Завершить сеанс").click(); verify(service, never()).request(any(), any(), any());
        walk(view).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow().setValue(true);
        when(service.request(any(), any(), any())).thenReturn(command(State.PENDING, null, null));
        button(view, "Завершить сеанс").click(); verify(service).request(state.id, target, "причина");
    }
    @Test void uncertainSendAndReopeningKeepSameIdAndFrozenReason() {
        var first = view(); reason(first).setValue("причина"); var id = state.id;
        when(service.request(id, target, "причина")).thenThrow(new OutcomeUnknownException(id, new IllegalStateException("lost reply")))
                .thenReturn(command(State.PENDING, null, null));
        button(first, "Завершить сеанс").click(); assertThat(text(first)).contains("Результат отправки не подтверждён");
        var reopened = view(); reason(reopened).setValue("не использовать"); button(reopened, "Повторить отправку").click();
        verify(service, times(2)).request(id, target, "причина"); assertThat(state.id).isEqualTo(id);
    }
    @Test void pendingDeadlineIsNotTurnedIntoExpiredAndDoneDoesNotClaimPhysicalClosure() {
        state.attempted = true; state.inspection = inspection(command(State.PENDING, null, null), "ACTIVE", NOW.plusSeconds(181));
        var view = view(); assertThat(text(view)).contains("Срок истёк, результат не подтверждён");
        assertThat(state.inspection.command().state()).isEqualTo(State.PENDING);
        state.inspection = inspection(command(State.DONE, "REVOKED", SessionTerminationService.RESULT_AUDIT_UNCONFIRMED), "CLOSING", NOW);
        view.selectionChanged(); assertThat(text(view)).contains("Отзыв подтверждён", "Закрывается", "Результат не подтверждён в SECURITY-журнале").doesNotContain("Завершён (подтверждено");
        state.inspection = inspection(command(State.DONE, "REVOKED", null), "ENDED", NOW); view.selectionChanged();
        assertThat(text(view)).contains("Завершён (подтверждено реестром)");
    }
    @Test void missingRegistryRowAndNotFoundDoNotInventEndedWhileUnsupportedIsHumanReadable() {
        state.attempted = true; state.inspection = inspection(command(State.DONE, "NOT_FOUND", null), null, NOW);
        var view = view(); assertThat(text(view)).contains("Вход у владельца не найден", "физическое закрытие не подтверждено");
        var missingOwner = new SessionTerminationDialog(service, target, session, null, state, () -> false,
                () -> SessionTerminationPanel.inspect(service, target, state), refreshed);
        assertThat(text(missingOwner)).contains("JVM неизвестна", "Вход у владельца не найден");
        state.inspection = inspection(command(State.UNSUPPORTED, "PROTOCOL_VERSION", null), "ACTIVE", NOW); view.selectionChanged();
        assertThat(text(view)).contains("JVM не поддерживает эту команду");
    }
    @Test void existingPendingCommandIsObservedWithoutResendingIt() {
        var view = view(); reason(view).setValue("причина"); var existing = UUID.randomUUID();
        when(service.request(any(), any(), any())).thenThrow(new PendingCommandException(existing));
        button(view, "Завершить сеанс").click(); assertThat(state.id).isEqualTo(existing);
        verify(service).inspect(existing); assertThat(state.retry).isFalse(); verify(service, times(1)).request(any(), any(), any());
    }
    @Test void lossOfSelectionOrRoleDisablesSendAndDoesNotReadCommandWithoutAdmin() {
        var view = view(); reason(view).setValue("причина"); current.set(false); view.selectionChanged();
        assertThat(button(view, "Завершить сеанс").isEnabled()).isFalse(); button(view, "Завершить сеанс").click();
        verify(service, never()).request(any(), any(), any());
        state.attempted = true; authenticate(false); view.refreshStatus(); verify(service, never()).inspect(any());
    }
    @Test void failedInspectionPreservesKnownOutcomeAndAuditFailureAllowsOnlySameIdRetry() {
        var view = view(); reason(view).setValue("причина"); var id = state.id;
        when(service.request(any(), any(), any())).thenThrow(new AuditUnavailableException(id)); button(view, "Завершить сеанс").click();
        assertThat(text(view)).contains("Аудит запроса не подтверждён"); assertThat(state.retry).isTrue();
        state.inspection = inspection(command(State.DONE, "REVOKED", null), "CLOSING", NOW); state.retry = false;
        when(service.inspect(id)).thenThrow(new IllegalStateException("offline")); view.refreshStatus();
        assertThat(text(view)).contains("Отзыв подтверждён", "последние полученные сведения"); assertThat(state.retry).isFalse();
        state.inspection = null; state.command = command(State.DONE, "REVOKED", SessionTerminationService.RESULT_AUDIT_UNCONFIRMED);
        view.selectionChanged(); assertThat(text(view)).contains("Отзыв подтверждён", "Результат не подтверждён в SECURITY-журнале");
    }
    @Test void delayedClosureAndUnconfirmedAuditNeverOfferANewRequest() {
        state.attempted = true;
        state.inspection = new Inspection(command(State.DONE, "REVOKED", SessionTerminationService.RESULT_AUDIT_UNCONFIRMED),
                new SessionStatus("CLOSING", NOW, NOW, "REVOKED", "{\"schemaVersion\":2,\"running\":[],\"closure\":{\"state\":\"WAITING_LOCK\",\"waitMillis\":660000,\"delayed\":true}}"), NOW);
        assertThat(text(view())).contains("Завершение задерживается", "Результат не подтверждён в SECURITY-журнале");
        assertThat(SessionTerminationPanel.canStartAgain(state)).isFalse(); assertThat(SessionTerminationPanel.finished(state)).isFalse();
        state.inspection = inspection(command(State.FAILED, "NOT_ACTIVE", SessionTerminationService.RESULT_AUDIT_UNCONFIRMED), "ACTIVE", NOW);
        assertThat(SessionTerminationPanel.canStartAgain(state)).isFalse();
        state.inspection = inspection(command(State.FAILED, "NOT_ACTIVE", null), "ACTIVE", NOW);
        assertThat(SessionTerminationPanel.canStartAgain(state)).isTrue();
        state.inspection = null; state.retry = true; assertThat(SessionTerminationPanel.canStartAgain(state)).isFalse();
    }
    @Test void wrongAddressInInspectionPreservesPreviousEvidenceAndNeverRebindsTheDialog() {
        state.attempted = true; var previous = inspection(command(State.PENDING, null, null), "ACTIVE", NOW); state.inspection = previous;
        var foreign = new Target(UUID.randomUUID(), UUID.randomUUID(), "alice");
        var bad = new Command(state.id, 1, foreign, "operator", null, "причина", NOW, NOW.plusSeconds(180), State.DONE, NOW, NOW, "REVOKED", null);
        when(service.inspect(state.id)).thenReturn(Optional.of(inspection(bad, "ENDED", NOW)));
        var view = view(); view.refreshStatus(); assertThat(state.inspection).isSameAs(previous); assertThat(state.readFailed).isTrue();
        assertThat(text(view)).contains("Ожидает исполнения владельцем", "последние полученные сведения").doesNotContain("Завершён (подтверждено");
    }
    static Stream<Component> walk(Component component) { return Stream.concat(Stream.of(component), component.getChildren().flatMap(SessionTerminationDialogTest::walk)); }
    static Button button(Component component, String text) { return ((SessionTerminationDialog)component).getFooter().getElement().getChildren().flatMap(element -> element.getComponent().stream()).filter(Button.class::isInstance).map(Button.class::cast).filter(button -> text.equals(button.getText())).findFirst().orElseThrow(); }
    static TextArea reason(Component component) { return walk(component).filter(TextArea.class::isInstance).map(TextArea.class::cast).findFirst().orElseThrow(); }
    static String text(Component component) { return String.join("\n", walk(component).filter(com.vaadin.flow.component.html.Span.class::isInstance).map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText).toList()); }
}
