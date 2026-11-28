package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.ServletException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class TraceRequestFilterTest {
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
