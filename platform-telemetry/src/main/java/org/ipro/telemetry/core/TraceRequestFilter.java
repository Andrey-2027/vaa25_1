package org.ipro.telemetry.core;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.UserContext;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * HTTP-фильтр: проставляет traceId (из заголовка X-Trace-Id, если формат
 * валиден, иначе новый UUID), sessionKey и user в MDC на время запроса.
 * Если для пользователя (или для всех) активно окно L2-трассировки —
 * дополнительно ставится флаг {@link MdcKeys#TRACE}: операции запроса
 * соберут детальную трассу (SQL-тексты, полное дерево, trace-файл).
 */
public class TraceRequestFilter extends OncePerRequestFilter {

    private static final String TRACE_HEADER = "X-Trace-Id";

    private static final String UUID_PATTERN =
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";

    private final TraceService traceService;

    public TraceRequestFilter(TraceService traceService) {
        this.traceService = traceService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        String traceId = resolveTraceId(request);
        UUID sessionKey = HttpSessionKeys.authenticatedSessionKey(request);
        try (var sessionScope = SessionKeys.bind(sessionKey);
             var correlation = ErrorOccurrences.openRequest(traceId)) {
            MDC.put(MdcKeys.TRACE_ID, traceId);
            MDC.remove(MdcKeys.SESSION);
            if (sessionKey == null) {
                MDC.remove(MdcKeys.SESSION_KEY);
            } else {
                MDC.put(MdcKeys.SESSION_KEY, sessionKey.toString());
            }
            String user = currentUser();
            MDC.put(MdcKeys.USER, user);
            if (traceService != null && traceService.isTraceActive(user)) {
                MDC.put(MdcKeys.TRACE, "1");
            } else {
                MDC.remove(MdcKeys.TRACE);
            }
            filterChain.doFilter(request, response);
        } finally {
            if (previousMdc == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previousMdc);
            }
        }
    }

    private String resolveTraceId(HttpServletRequest request) {
        String incoming = request.getHeader(TRACE_HEADER);
        if (incoming != null && incoming.matches(UUID_PATTERN)) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }

    private String currentUser() {
        return UserContext.defaultInstance().currentUsername();
    }
}
