package org.ip.views.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.textfield.TextArea;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.ipro.telemetry.api.RegistryReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class MaintenanceControlBarTest {
    private static final Instant NOW = Instant.parse("2026-12-21T09:00:00Z");
    private final MaintenancePolicyService service = mock(MaintenancePolicyService.class);
    private MaintenanceControlBar current;

    @BeforeEach void setup() {
        UI.setCurrent(new UI()); admin();
        when(service.enabled()).thenReturn(true);
        when(service.read()).thenReturn(policy(Mode.OPEN, 7));
    }
    @AfterEach void cleanup() { UI.setCurrent(null); SecurityContextHolder.clearContext(); }

    @Test void disabledAndMissingServicesDoNotReadPolicy() {
        when(service.enabled()).thenReturn(false);
        var bar = bar(); bar.refresh();
        assertThat(bar.isVisible()).isFalse(); verify(service, never()).read();
        var missing = new MaintenanceControlBar(null, Duration.ofSeconds(60)); missing.refresh();
        assertThat(missing.isVisible()).isFalse();
    }

    @Test void countsOnlyFreshJvmSupportWithoutServiceCallsAndDoesNotCountPeriodAsCurrent() {
        var bar = bar(); bar.refresh();
        bar.snapshot(snapshot(RegistryReader.Request.current()));
        assertThat(text(bar)).contains("Вход открыт", "Проверка входа · 1 из 2 JVM");
        button(bar, "Подробнее").click();
        assertThat(text(dialog())).contains("без поддержки — 1", "без свежей связи — 1", "admin", "Причина");
        dialog().close();
        bar.snapshot(snapshot(RegistryReader.Request.retained(NOW.minusSeconds(3600), NOW)));
        assertThat(text(bar)).contains("Поддержка JVM неизвестна");
        bar.snapshot(null); assertThat(text(bar)).contains("Поддержка JVM неизвестна");
        verify(service, times(1)).read();
    }

    @Test void failedReadShowsUnknownAndNeverOffersAnOpeningActionFromOldPolicy() {
        var bar = bar(); bar.refresh();
        when(service.read()).thenThrow(new IllegalStateException("SQL secret")); bar.refresh();
        assertThat(text(bar)).contains("Режим входа неизвестен").doesNotContain("SQL secret");
        assertThat(button(bar, "Закрыть вход").isEnabled()).isFalse();
    }

    @Test void submitsExpectedVersionAndTrimmedReasonOnceThenRefreshesPolicy() {
        var bar = bar(); bar.refresh(); button(bar, "Закрыть вход").click();
        Dialog dialog = dialog(); TextArea reason = field(dialog);
        Button submit = button(dialog, "Закрыть вход");
        submit.click(); assertThat(reason.isInvalid()).isTrue(); verify(service, never()).change(anyLong(), any(), anyString());
        reason.setValue("  Плановые работы  ");
        when(service.change(7, Mode.LOGIN_BLOCKED, "Плановые работы")).thenReturn(policy(Mode.LOGIN_BLOCKED, 8));
        when(service.read()).thenReturn(policy(Mode.LOGIN_BLOCKED, 8));
        submit.click(); submit.click();
        verify(service, times(1)).change(7, Mode.LOGIN_BLOCKED, "Плановые работы");
        assertThat(dialog.isOpened()).isFalse(); assertThat(text(bar)).contains("Вход закрыт");
        assertThat(button(bar, "Открыть вход").isEnabled()).isTrue();
    }

    @Test void reopeningUsesTheVersionDisplayedInTheDialog() {
        when(service.read()).thenReturn(policy(Mode.LOGIN_BLOCKED, 12));
        var bar = bar(); bar.refresh(); button(bar, "Открыть вход").click();
        Dialog dialog = dialog(); field(dialog).setValue("Проверка завершена");
        button(dialog, "Открыть вход").click();
        verify(service).change(12, Mode.OPEN, "Проверка завершена");
    }

    @Test void conflictAndUnknownCommitFreezeTheAttemptAndReadCurrentState() {
        for (RuntimeException failure : List.of(new MaintenancePolicyService.VersionConflictException(7, 8),
                new MaintenancePolicyService.OutcomeUnknownException(UUID.randomUUID(), new IllegalStateException("SQL secret")),
                new MaintenancePolicyService.AuditUnavailableException(null))) {
            reset(service); when(service.enabled()).thenReturn(true); when(service.read()).thenReturn(policy(Mode.OPEN, 7));
            if (failure instanceof MaintenancePolicyService.OutcomeUnknownException) {
                when(service.read()).thenReturn(policy(Mode.OPEN, 7)).thenThrow(new IllegalStateException("SQL secret"));
            }
            when(service.change(anyLong(), any(), anyString())).thenThrow(failure);
            var bar = bar(); bar.refresh(); button(bar, "Закрыть вход").click();
            Dialog dialog = dialog(); field(dialog).setValue("Работы");
            Button submit = button(dialog, "Закрыть вход"); submit.click(); submit.click();
            assertThat(submit.isEnabled()).isFalse(); assertThat(field(dialog).isReadOnly()).isTrue();
            assertThat(dialog.isOpened()).isTrue(); assertThat(text(dialog)).doesNotContain("SQL secret");
            if (failure instanceof MaintenancePolicyService.OutcomeUnknownException) {
                assertThat(text(bar)).contains("Режим входа неизвестен");
                assertThat(text(dialog)).doesNotContain("Состояние перечитано");
            }
            verify(service, times(1)).change(7, Mode.LOGIN_BLOCKED, "Работы");
            verify(service, times(2)).read(); dialog.close(); UI.getCurrent().remove(bar);
        }
    }

    @Test void lostRolePreventsSendingAndReading() {
        var bar = bar(); bar.refresh(); button(bar, "Закрыть вход").click();
        Dialog dialog = dialog(); field(dialog).setValue("Работы"); SecurityContextHolder.clearContext();
        button(dialog, "Закрыть вход").click();
        assertThat(bar.isVisible()).isFalse(); verify(service, never()).change(anyLong(), any(), anyString());
        verify(service, times(1)).read();
    }

    @Test void panelRefreshesPolicyEvenWhenRegistryIsDisabledOrUnavailable() {
        var reader = mock(RegistryReader.class);
        when(reader.read(any())).thenReturn(snapshot(RegistryReader.Request.current()));
        var panel = new PresencePanel(reader); panel.configureMaintenance(service);
        verify(service, never()).read(); panel.onShow(); verify(service).read();
        when(reader.read(any())).thenThrow(new IllegalStateException("offline")); panel.refresh();
        assertThat(text(panel)).contains("Поддержка JVM неизвестна");
        assertThat(button(panel, "Закрыть вход").isEnabled()).isTrue(); verify(service, times(2)).read();
        var noRegistry = new PresencePanel(null); noRegistry.configureMaintenance(service); noRegistry.onShow();
        assertThat(button(noRegistry, "Закрыть вход").isEnabled()).isTrue();
    }

    @Test void closingWarnsAboutIncompleteUnknownAndAgedCoverage() {
        var bar = bar(); bar.refresh();
        button(bar, "Закрыть вход").click();
        assertThat(text(dialog())).contains("Полнота поддержки запрета входа неизвестна");
        dialog().close();
        bar.snapshot(snapshot(RegistryReader.Request.current()));
        button(bar, "Закрыть вход").click();
        assertThat(text(dialog())).contains("без поддержки — 1", "с включённой проверкой");
        dialog().close();
        bar.snapshot(snapshot(RegistryReader.Request.current()),
                System.nanoTime() - Duration.ofMinutes(2).toNanos());
        button(bar, "Закрыть вход").click();
        assertThat(text(dialog())).contains("Свежих JVM с проверкой входа — 0", "без свежей связи — 3");
    }

    private MaintenanceControlBar bar() {
        var bar = new MaintenanceControlBar(service, Duration.ofSeconds(60)); current = bar; return bar;
    }
    private static MaintenancePolicy policy(Mode mode, long version) { return new MaintenancePolicy(mode, version, "admin", NOW, "Причина обслуживания"); }
    private static void admin() {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }
    private static RegistryReader.Snapshot snapshot(RegistryReader.Request request) {
        return new RegistryReader.Snapshot(RegistryReader.Availability.AVAILABLE, NOW, request,
                List.of(instance(true, NOW), instance(false, NOW), instance(true, NOW.minusSeconds(120))), List.of());
    }
    private static RegistryReader.Instance instance(boolean supported, Instant heartbeat) {
        return new RegistryReader.Instance(UUID.randomUUID(), "desktop", "DEV", "pc", 1, 8080, "test", 1,
                supported ? Set.of("MAINTENANCE_GATE") : Set.of(), NOW.minusSeconds(3600), heartbeat, "UP", null,
                0, 0, 0, 0L, 1, 0, null);
    }
    private static Stream<Component> walk(Component component) { return Stream.concat(Stream.of(component), component.getChildren().flatMap(MaintenanceControlBarTest::walk)); }
    private static String text(Component component) { return walk(component).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).collect(java.util.stream.Collectors.joining(" ")); }
    private static Button button(Component component, String label) {
        Stream<Component> components = component instanceof Dialog dialog
                ? dialog.getFooter().getElement().getChildren().flatMap(element -> element.getComponent().stream()) : walk(component);
        return components.filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.getText().equals(label)).findFirst().orElseThrow();
    }
    private Dialog dialog() { return current.activeDialog(); }
    private static TextArea field(Component component) { return walk(component).filter(TextArea.class::isInstance).map(TextArea.class::cast).findFirst().orElseThrow(); }
}
