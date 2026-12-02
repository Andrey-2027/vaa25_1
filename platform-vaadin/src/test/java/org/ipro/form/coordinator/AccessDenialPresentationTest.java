package org.ipro.form.coordinator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.UUID;
import org.ipro.rls.c5.C5AccessDeniedException;
import org.ipro.rls.c5.C5DecisionReason;
import org.ipro.rls.c5.C5Operation;
import org.ipro.rls.c5.C5PermissionDecision;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.core.SecurityEventLogger;
import org.ipro.telemetry.core.TelemetryBridge;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class AccessDenialPresentationTest {
    @Test void wrappedDenialKeepsTheDiagnosticReferenceAndHidesTheInternalKey() {
        var previousSink = TelemetryBridge.getSink();
        var previousSecurity = SecurityContextHolder.getContext();
        var previousMdc = MDC.getCopyOfContextMap();
        var sink = mock(EventSink.class);
        var traceId = UUID.randomUUID().toString();
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", "", java.util.List.of()));
        SecurityContextHolder.setContext(security);
        TelemetryBridge.setSink(sink);
        MDC.put("traceId", traceId);
        try (var request = ErrorOccurrences.openRequest(traceId)) {
            String key = "ENTITY:example.Item";
            var failure = new C5AccessDeniedException(C5PermissionDecision.denied(
                    C5DecisionReason.ENTITY_PERMISSION_DENIED, key, C5Operation.UPDATE));
            var denial = new SecurityEventLogger(sink).recordDenial(failure, null, "operator", traceId);
            var report = AccessDenialPresentation.describe(new IllegalStateException("application wrapper", failure), "Сохранение", null);
            assertThat(report.message()).contains(denial.reference()).doesNotContain(key);
            assertThat(report.administrativeDetails()).isEmpty();
        } finally {
            if (previousSink == null) TelemetryBridge.clearSink(sink); else TelemetryBridge.setSink(previousSink);
            SecurityContextHolder.setContext(previousSecurity);
            if (previousMdc == null) MDC.clear(); else MDC.setContextMap(previousMdc);
        }
    }
}
