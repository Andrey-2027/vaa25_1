package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.ServletException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.SessionKeys;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

class TraceRequestFilterTest {
    @Test
    void onlySessionAuthenticationCanAttributeAnExistingCookie() throws Exception {
        var request = new MockHttpServletRequest();
        var session = request.getSession();
        SessionKeys.startInteractiveLogin(session::setAttribute);
        var key = SessionKeys.read(session::getAttribute);
        var saved = SecurityContextHolder.createEmptyContext();
        saved.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice", null, java.util.List.of()));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, saved);

        var previous = SecurityContextHolder.getContext();
        var filter = new TraceRequestFilter(null);
        var outerKey = UUID.randomUUID();
        try (var scope = SessionKeys.bind(outerKey)) {
            SecurityContextHolder.setContext(saved);
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                assertThat(SessionKeys.current()).isEqualTo(key);
                assertThat(MDC.get(MdcKeys.SESSION_KEY)).isEqualTo(key.toString());
                assertThat(MDC.get(MdcKeys.SESSION)).isNull();
            });
            assertThat(SessionKeys.current()).isEqualTo(outerKey);

            var stateless = SecurityContextHolder.createEmptyContext();
            stateless.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice", null, java.util.List.of()));
            SecurityContextHolder.setContext(stateless);
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                assertThat(SessionKeys.current()).isNull();
                assertThat(MDC.get(MdcKeys.SESSION_KEY)).isNull();
            });
            assertThat(SessionKeys.current()).isEqualTo(outerKey);
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    @Test
    void restoresExternalMdcAndClearsCorrelationWhenTheChainThrows() throws Exception {
        var external = Map.of(MdcKeys.TRACE_ID, "external", MdcKeys.SESSION, "external-session",
                MdcKeys.TRACE, "1", "callerTag", "keep");
        var oldMdc = MDC.getCopyOfContextMap();
        MDC.setContextMap(external);
        try {
            var filter = new TraceRequestFilter(null);
            var failure = new IllegalStateException("same instance");
            var first = new AtomicReference<ErrorOccurrences.Reference>();
            assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(),
                    (request, response) -> {
                        assertThat(MDC.get(MdcKeys.TRACE_ID)).isNotEqualTo("external");
                        assertThat(MDC.get(MdcKeys.SESSION)).isNull();
                        assertThat(MDC.get(MdcKeys.TRACE)).isNull();
                        first.set(ErrorOccurrences.identify(failure, null));
                        throw new ServletException(failure);
                    })).isInstanceOf(ServletException.class);

            assertThat(MDC.getCopyOfContextMap()).isEqualTo(external);
            filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), (request, response) -> {
                var next = ErrorOccurrences.identify(failure, null);
                assertThat(next.occurrenceId()).isNotEqualTo(first.get().occurrenceId());
                assertThat(next.traceId()).isNotEqualTo(first.get().traceId());
            });
            assertThat(MDC.getCopyOfContextMap()).isEqualTo(external);
        } finally {
            if (oldMdc == null) MDC.clear(); else MDC.setContextMap(oldMdc);
        }
    }
}
