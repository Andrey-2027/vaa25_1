package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.core.DbClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class MaintenancePolicyConfigurationTest {
    final DataSource source = mock(DataSource.class);
    final EventSink sink = mock(EventSink.class);
    final JdbcTemplate jdbc = new JdbcTemplate(source);
    final DbClock clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
    final TelemetryAutoConfiguration config = new TelemetryAutoConfiguration(new TelemetryProperties());
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

    @Test void rolesAreCheckedByServiceBeforeAnyJdbcOrAuditIncludingDisabledState() {
        for (boolean enabled : new boolean[] {false, true}) {
            var service = config.maintenancePolicyService(jdbc, clock, sink, enabled, 2, 500, 5);
            assertThat(service.enabled()).isEqualTo(enabled);
            assertThatThrownBy(service::read).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> service.change(1, Mode.LOGIN_BLOCKED, "reason")).isInstanceOf(AccessDeniedException.class);
            for (var auth : List.of(
                    UsernamePasswordAuthenticationToken.authenticated("user", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))),
                    UsernamePasswordAuthenticationToken.authenticated("admin", null, List.of(new SimpleGrantedAuthority("ADMIN"))),
                    UsernamePasswordAuthenticationToken.unauthenticated("admin", null),
                    new AnonymousAuthenticationToken("key", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))))) {
                SecurityContextHolder.getContext().setAuthentication(auth);
                assertThatThrownBy(service::read).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> service.change(1, Mode.LOGIN_BLOCKED, "reason")).isInstanceOf(AccessDeniedException.class);
            }
            SecurityContextHolder.clearContext();
        }
        verifyNoInteractions(source, sink);
    }

    @Test void disabledIsIndependentOfRegistryAndNeverQueriesMissingPolicy() {
        var service = config.maintenancePolicyService(jdbc, clock, sink, false, 2, 500, 5);
        admin();
        assertThatThrownBy(service::read).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.change(1, Mode.LOGIN_BLOCKED, "reason")).isInstanceOf(UnsupportedOperationException.class);
        // Enabling administrative support does not require presence/registry beans or read DB at startup.
        assertThat(config.maintenancePolicyService(jdbc, clock, sink, true, 2, 500, 5).enabled()).isTrue();
        verifyNoInteractions(source, sink);
    }

    @Test void invalidRequestsDoNotReachAuditOrDatabase() {
        var service = config.maintenancePolicyService(jdbc, clock, sink, true, 2, 500, 5);
        admin();
        for (String reason : new String[] {null, "", "  ", "x".repeat(501)})
            assertThatThrownBy(() -> service.change(1, Mode.LOGIN_BLOCKED, reason)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.change(0, Mode.OPEN, "reason")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.change(1, null, "reason")).isInstanceOf(NullPointerException.class);
        verifyNoInteractions(source, sink);
    }

    @Test void invalidTimeoutsAreRejectedWithoutDatabaseAccess() {
        for (int[] limits : new int[][] {{0,500,5},{2,0,5},{2,2000,5},{2,500,1}})
            assertThatThrownBy(() -> config.maintenancePolicyService(jdbc, clock, sink, true, limits[0], limits[1], limits[2]))
                    .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(source, sink);
    }

    @Test void admissionGateSkipsDatabaseWhenDisabledOrAdmin() {
        var disabledService = config.maintenancePolicyService(jdbc, clock, sink, false, 2, 500, 5);
        var disabledGate = config.maintenanceAdmissionGate(disabledService);
        assertThat(disabledGate.enabled()).isFalse();
        assertThat(disabledGate.check(false).outcome()).isEqualTo(org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.ALLOW);
        assertThat(disabledGate.check(true).outcome()).isEqualTo(org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.ALLOW);

        var enabledService = config.maintenancePolicyService(jdbc, clock, sink, true, 2, 500, 5);
        var enabledGate = config.maintenanceAdmissionGate(enabledService);
        assertThat(enabledGate.enabled()).isTrue();
        assertThat(enabledGate.check(true).outcome()).isEqualTo(org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.ALLOW);
        assertThat(enabledGate).isNotInstanceOf(org.ipro.telemetry.api.MaintenancePolicyService.class);
        verifyNoInteractions(source, sink);
    }

    @Test void admissionGateFailsClosedOnDatabaseError() throws Exception {
        when(source.getConnection()).thenThrow(new java.sql.SQLException("database offline"));
        var service = config.maintenancePolicyService(jdbc, clock, sink, true, 2, 500, 5);
        var gate = config.maintenanceAdmissionGate(service);
        var decision = gate.check(false);
        assertThat(decision.outcome()).isEqualTo(org.ipro.telemetry.api.MaintenanceAdmissionGate.Outcome.UNAVAILABLE);
        assertThat(decision.reason()).isNull();
    }

    private static void admin() {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }
}
