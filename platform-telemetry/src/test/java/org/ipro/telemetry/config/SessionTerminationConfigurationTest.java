package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.ipro.telemetry.api.SessionTerminationService.Target;
import org.ipro.telemetry.core.DbClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class SessionTerminationConfigurationTest {
    private final DataSource source = mock(DataSource.class);
    private final JdbcTemplate jdbc = new JdbcTemplate(source);
    private final DbClock clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
    private final TelemetryAutoConfiguration config = new TelemetryAutoConfiguration(new TelemetryProperties());
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

    @Test void disabledAndUnauthorizedPathsNeverInspectMissingCommandSchema() {
        var service = config.sessionTerminationService(jdbc, clock, mock(org.ipro.telemetry.api.EventSink.class), false, false, "3m", "60s", 2, 500, 5);
        var target = new Target(UUID.randomUUID(), UUID.randomUUID(), "user");
        assertThat(service.enabled()).isFalse();
        assertThatThrownBy(() -> service.request(UUID.randomUUID(), target, "reason")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.find(UUID.randomUUID())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.inspect(UUID.randomUUID())).isInstanceOf(AccessDeniedException.class);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated("admin", null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertThatThrownBy(() -> service.request(UUID.randomUUID(), target, "reason")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.find(UUID.randomUUID())).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.inspect(UUID.randomUUID())).isInstanceOf(UnsupportedOperationException.class);
        var enabledService = config.sessionTerminationService(jdbc, clock, mock(org.ipro.telemetry.api.EventSink.class), true, true, "3m", "60s", 2, 500, 5);
        for (var invalid : List.of(
                UsernamePasswordAuthenticationToken.authenticated("user",null,List.of(new SimpleGrantedAuthority("ROLE_USER"))),
                UsernamePasswordAuthenticationToken.unauthenticated("admin",null),
                new org.springframework.security.authentication.AnonymousAuthenticationToken("key","anonymous",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))))) {
            SecurityContextHolder.getContext().setAuthentication(invalid);
            assertThatThrownBy(() -> enabledService.request(UUID.randomUUID(),target,"reason")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> enabledService.find(UUID.randomUUID())).isInstanceOf(AccessDeniedException.class);
        }
        verifyNoInteractions(source);
    }
    @Test void enablingRequiresRegistryBeforeAnyDatabaseAccess() {
        assertThatThrownBy(() -> config.sessionTerminationService(jdbc, clock, mock(org.ipro.telemetry.api.EventSink.class), false, true, "3m", "60s", 2, 500, 5))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(source);
    }
    @Test void durationOverrideIsValidatedWithoutTouchingTheDatabase() {
        assertThat(config.sessionTerminationService(jdbc, clock, mock(org.ipro.telemetry.api.EventSink.class), true, true, "7m", "60s", 2, 500, 5).enabled()).isTrue();
        for (String invalid : List.of("0s", "-3m", "0.5s"))
            assertThatThrownBy(() -> config.sessionTerminationService(jdbc, clock, mock(org.ipro.telemetry.api.EventSink.class), true, true, invalid, "60s", 2, 500, 5))
                    .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(source);
    }
    @Test void persistenceCannotBeEnabledForTheRevocationProtocolAndGatePrecedesTelemetry() {
        var presence=new org.ipro.telemetry.core.LocalPresenceRegistry();
        var identity=new org.ipro.telemetry.core.TelemetryRunIdentity("test",org.ipro.telemetry.core.TelemetryRunIdentity.Kind.DEV,"test");
        assertThatThrownBy(()->config.sessionCommandExecutor(jdbc,clock,presence,identity,mock(org.ipro.telemetry.api.EventSink.class),true,"15s","60s",32,256,2,500,5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(config.sessionRevocationFilter(presence).getOrder()).isZero();
        assertThat(config.sessionIdentityCaptureFilter().getOrder()).isEqualTo(-101);
        verifyNoInteractions(source);
    }
}
