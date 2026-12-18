package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import javax.sql.DataSource;
import java.time.Duration;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

class AddressedTraceConfigurationTest {
    @Test void unavailableDatabaseKeepsTheExistingStartUnavailableContract() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new java.sql.SQLException("offline", "08006"));
        var clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
        var trace = new org.ipro.telemetry.core.TraceServiceImpl(new JdbcTemplate(source), () -> mock(EventSink.class),
                true, clock, true, true, new LocalPresenceRegistry(clock));
        var previous = org.springframework.security.core.context.SecurityContextHolder.getContext();
        try {
            var auth = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
            auth.setAuthentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated("operator", null,
                    java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
            org.springframework.security.core.context.SecurityContextHolder.setContext(auth);
            assertThatThrownBy(() -> trace.startWindow(org.ipro.telemetry.api.TraceService.Scope.all(), 1))
                    .isInstanceOfSatisfying(org.ipro.telemetry.api.TraceService.StartUnavailableException.class,
                            failure -> assertThat(failure.availability()).isEqualTo(org.ipro.telemetry.api.TraceService.StartAvailability.DATABASE_TIME_UNAVAILABLE));
        } finally { org.springframework.security.core.context.SecurityContextHolder.setContext(previous); }
    }
    @Test void featureIsExplicitAndDependsOnRegistrySyncWithoutProbingFutureSchema() {
        var source = mock(DataSource.class); var jdbc = new JdbcTemplate(source);
        var clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
        var config = new TelemetryAutoConfiguration(new TelemetryProperties());
        @SuppressWarnings("unchecked") ObjectProvider<LocalPresenceRegistry> presence = mock(ObjectProvider.class);
        when(presence.getIfAvailable()).thenReturn(new LocalPresenceRegistry(clock));
        assertThat(config.configuredTraceService(jdbc, mock(EventSink.class), clock, false, false, false, "60s", presence)
                .addressedTracingEnabled()).isFalse();
        assertThat(config.configuredTraceService(jdbc, mock(EventSink.class), clock, true, true, true, "60s", presence)
                .addressedTracingEnabled()).isTrue();
        assertThatThrownBy(() -> config.configuredTraceService(jdbc, mock(EventSink.class), clock, true, false, true, "60s", presence))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(source);
    }
}
