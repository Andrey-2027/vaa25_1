package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.NoopEventSink;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class TraceStartAvailabilityTest {
    @org.junit.jupiter.api.BeforeEach void admin(){org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
            org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated("operator",null,
                    java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));}
    @org.junit.jupiter.api.AfterEach void clearSecurity(){org.springframework.security.core.context.SecurityContextHolder.clearContext();}

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DbClock clock = mock(DbClock.class);
    private final TelemetryProperties properties = new TelemetryProperties();
    private final TelemetryAutoConfiguration configuration = new TelemetryAutoConfiguration(properties);

    @Test
    void disabledJournalBlocksBothStartsEvenWithAnActiveSink() {
        properties.setDbJournal(false);
        TraceService trace = configuration.createTraceService(jdbc, mock(EventSink.class), clock, "false", false);

        assertBothStartsRejected(trace, "ipro.telemetry.db-journal=true");

        verifyNoInteractions(jdbc);
        assertThat(trace.activeTraces()).isEmpty();
    }

    @Test
    void noopSinkBlocksBothStartsBeforeEitherDatabaseOrClockIsConsulted() {
        TraceService trace = configuration.createTraceService(jdbc, NoopEventSink.INSTANCE, clock, "false", false);
        assertBothStartsRejected(trace, "active event sink");
        verifyNoInteractions(jdbc, clock);
    }

    @Test
    void enabledJournalWithAnActiveSinkMakesStartAvailable() {
        TraceService trace = configuration.createTraceService(jdbc, mock(EventSink.class), clock, "false", false);
        assertThat(trace.startAvailability()).isEqualTo(TraceService.StartAvailability.AVAILABLE);
        verifyNoInteractions(jdbc, clock);
    }

    private static void assertBothStartsRejected(TraceService trace, String reason) {
        assertThatIllegalStateException().isThrownBy(() -> trace.startTrace("alice", 5)).withMessageContaining(reason);
        assertThatIllegalStateException().isThrownBy(() -> trace.startTraceForAll(5)).withMessageContaining(reason);
    }
}
