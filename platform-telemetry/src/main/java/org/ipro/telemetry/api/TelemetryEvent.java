package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Единое событие телеметрии. Переносится в EventSink и записывается
 * в файл и/или БД-журнал.
 */
public record TelemetryEvent(
        EventType type,
        String level,
        Instant startedAt,
        Long durationMs,
        String traceId,
        String userId,
        String sessionId,
        String operation,
        String entity,
        String entityId,
        Integer sqlCount,
        Long sqlTotalMs,
        boolean n1,
        String errorMessage,
        String payload,
        UUID sessionKey,
        UUID traceWindowId,
        Instant traceUntil) {

    public TelemetryEvent(EventType type, String level, Instant startedAt, Long durationMs, String traceId,
                          String userId, String sessionId, String operation, String entity, String entityId,
                          Integer sqlCount, Long sqlTotalMs, boolean n1, String errorMessage, String payload, UUID sessionKey) {
        this(type, level, startedAt, durationMs, traceId, userId, sessionId, operation, entity, entityId,
                sqlCount, sqlTotalMs, n1, errorMessage, payload, sessionKey, null, null);
    }

    /** Совместимость с потребителями исторического поля sessionId. */
    public TelemetryEvent(EventType type, String level, Instant startedAt, Long durationMs, String traceId,
                          String userId, String sessionId, String operation, String entity, String entityId,
                          Integer sqlCount, Long sqlTotalMs, boolean n1, String errorMessage, String payload) {
        this(type, level, startedAt, durationMs, traceId, userId, sessionId, operation, entity, entityId,
                sqlCount, sqlTotalMs, n1, errorMessage, payload, null);
    }
}
