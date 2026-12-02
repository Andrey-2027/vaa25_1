package org.ipro.telemetry.core;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TelemetryEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.event.EventListener;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.authentication.event.LogoutSuccessEvent;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;

/**
 * События безопасности (EventType.SECURITY): вход, неудачный вход, выход, отказ
 * прав RLS (rls:denied — см. {@code RlsPolicyEnforcer}, Фаза 8 RLS-плана).
 * Записываются через durable-путь {@link EventSink#acceptDurable} —
 * события безопасности не должны теряться при переполнении очереди.
 * IP клиента берётся из текущего HTTP-запроса, если он доступен.
 */
public final class SecurityEventLogger {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.security");

    private final EventSink sink;

    public SecurityEventLogger(EventSink sink) {
        this.sink = sink;
    }

    @EventListener
    public void onAuthenticationSuccess(AuthenticationSuccessEvent event) {
        emit("INFO", "auth:login", event.getAuthentication().getName(), null);
    }

    @EventListener
    public void onAuthenticationFailure(AuthenticationFailureBadCredentialsEvent event) {
        String message = event.getException() != null
                ? event.getException().getMessage() : null;
        emit("WARN", "auth:loginFailed", event.getAuthentication().getName(), message);
    }

    @EventListener
    public void onLogoutSuccess(LogoutSuccessEvent event) {
        emit("INFO", "auth:logout", event.getAuthentication().getName(), null);
    }

    private void emit(String level, String operation, String user, String errorMessage) {
        emitSecurityEvent(level, operation, user, errorMessage, Map.of(), null);
    }

    public AccessDenial recordDenial(AccessDeniedException failure, String action, String user, String traceId) {
        var occurrence = ErrorOccurrences.identify(failure, traceId);
        var denial = AccessDenial.capture(failure, action == null ? MDC.get(MdcKeys.OPERATION) : action, occurrence);
        recordDenial(denial, occurrence, user, MDC.get(MdcKeys.ENTITY), MDC.get(MdcKeys.ENTITY_ID));
        return denial;
    }

    public void recordDenial(AccessDenial denial, ErrorOccurrences.Reference occurrence, String user,
                             String contextEntity, String contextEntityId) {
        if (TelemetryGuard.isInsideLogging()) return;
        if (sink == null || sink.isNoop()) {
            log.warn("security denial: user={} reason={} reference={}", user, denial.reason(), denial.reference());
            return;
        }
        try {
            ErrorOccurrences.reportAccessDenialOnce(occurrence, () -> {
                String operation = switch (denial.source()) {
                    case "c5" -> "c5:denied";
                    case "rls" -> "rls:denied";
                    default -> "ui:access-denied";
                };
                String entity = denial.entity();
                String entityId = null;
                if (entity != null && contextEntity != null && (entity.equals(contextEntity)
                        || entity.substring(entity.lastIndexOf('.') + 1).equals(contextEntity))) {
                    entityId = contextEntityId;
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("accessDenial", denial);
                payload.put("occurrenceId", occurrence.occurrenceId());
                payload.put("occurredAt", occurrence.occurredAt().toString());
                payload.put("operationId", occurrence.operationId());
                payload.put("traceId", occurrence.traceId());
                if(occurrence.origin()!=null) {
                    payload.put("instanceId",occurrence.origin().instanceId());
                    payload.put("runId",occurrence.origin().runId());
                    payload.put("build",occurrence.origin().build());
                }
                payload.put("ip", clientIp());
                UUID key = currentSessionKey();
                if (key != null) payload.put("sessionKey", key);
                sink.acceptDurable(new TelemetryEvent(EventType.SECURITY, "WARN", occurrence.occurredAt(),
                        null, occurrence.traceId(), user, null, operation,
                        SqlCaptureBudget.truncate(entity, 255), SqlCaptureBudget.truncate(entityId, 64),
                        null, null, false, SqlCaptureBudget.truncate(denial.message(), 1024), PayloadJson.json(payload), key));
                log.warn("security event: {} user={} reason={} reference={}",
                        operation, user, denial.reason(), denial.reference());
            });
        } catch (RuntimeException unavailable) {
            log.warn("security event write failed: reference={}", denial.reference(), unavailable);
        }
    }

    /**
     * Общий durable-путь SECURITY-событий: прикладной код (например, отказ прав RLS
     * в write-guard'е сервисов) шлёт событие с дополнительным payload'ом, который
     * объединяется с автоматическим ip клиента. Уровень "WARN" дополнительно
     * дублируется в лог "ipro.telemetry.security".
     */
    public void emitSecurityEvent(String level, String operation, String user, String errorMessage,
                                  Map<String, Object> extraPayload) {
        emitSecurityEvent(level, operation, user, errorMessage, extraPayload, currentSessionKey());
    }

    private void emitSecurityEvent(String level, String operation, String user, String errorMessage,
                                   Map<String, Object> extraPayload, UUID key) {
        String ip = clientIp();
        Map<String, Object> payload = new LinkedHashMap<>(extraPayload);
        payload.remove("sessionId");
        payload.put("ip", ip);
        if (key == null) {
            payload.remove("sessionKey");
        } else {
            payload.put("sessionKey", key);
        }
        sink.acceptDurable(new TelemetryEvent(
                EventType.SECURITY,
                level,
                Instant.now(),
                null,
                null,
                user,
                null,
                operation,
                null,
                null,
                null,
                null,
                false,
                errorMessage,
                PayloadJson.json(payload),
                key));
        if ("WARN".equals(level)) {
            log.warn("security event: {} user={} ip={} error={}", operation, user, ip, errorMessage);
        }
    }

    private static UUID currentSessionKey() {
        UUID key = SessionKeys.current();
        if (key == null && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            key = HttpSessionKeys.authenticatedSessionKey(attributes.getRequest());
        }
        return key;
    }

    private static String clientIp() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                HttpServletRequest request = attributes.getRequest();
                if (request != null) {
                    return request.getRemoteAddr();
                }
            }
        } catch (Exception ignored) {
            // без request-контекста IP недоступен
        }
        return "unknown";
    }
}
