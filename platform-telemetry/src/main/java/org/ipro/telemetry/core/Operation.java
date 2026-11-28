package org.ipro.telemetry.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.ErrorOccurrences;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.slf4j.MDC;

/**
 * Корневой фрейм операции: хранит traceId, пользователя, контекстные
 * ключи MDC, добавленные за время операции (для корректной очистки),
 * сообщение об ошибке при неудачном завершении, счётчики
 * нормализованных SQL для N+1-детекции, а также тип события
 * (ACTION — явная операция, пишется в журнал действий всегда;
 * PERF_METHOD — AOP-перехват, пишется только при аномалии)
 * и именованный контекст (entity/entityId) для журнала.
 */
public final class Operation extends Frame {

    private static final Origin DEFAULT_ORIGIN = new Origin("app", UUID.randomUUID().toString(), null);

    private final String operationId = UUID.randomUUID().toString();
    private final Origin origin;
    private final String traceId;
    private final String user;
    private final String sessionId;
    private final Instant startedAt;
    private final List<String> mdcKeysAdded = new ArrayList<>();
    private final Map<String, String> previousMdc;
    private final Map<String, Integer> sqlCounts = new HashMap<>();
    private final Map<String, String> context = new HashMap<>();
    private EventType eventType = EventType.PERF_METHOD;
    private boolean traceActive;
    private String errorMessage;
    private ErrorDetails errorDetails;
    private ErrorOccurrences.Reference occurrence;
    private ErrorOccurrences.Scope correlation;
    private int droppedFrames;
    private int nodeCount = 1;
    /** Field-level аудит: накопители изменений по ключу entity#id (см. FieldAuditListener). */
    private final Map<String, FieldAuditAccumulator> fieldAuditChanges = new HashMap<>();

    public Operation(String name, String traceId, String user, String sessionId) {
        this(name, traceId, user, sessionId, DEFAULT_ORIGIN);
    }

    public Operation(String name, String traceId, String user, String sessionId, Origin origin) {
        this(name, traceId, user, sessionId, origin, org.ipro.telemetry.api.TraceLimits.DEFAULT);
    }

    public Operation(String name, String traceId, String user, String sessionId, Origin origin,
                     org.ipro.telemetry.api.TraceLimits limits) {
        super(name);
        adoptSqlBudget(new SqlCaptureBudget(limits));
        this.origin = origin == null ? DEFAULT_ORIGIN : origin;
        this.traceId = traceId;
        this.user = user;
        this.sessionId = sessionId;
        this.startedAt = Instant.now();
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        this.previousMdc = mdc == null ? Map.of() : Map.copyOf(mdc);
    }

    static Origin defaultOrigin() {
        return DEFAULT_ORIGIN;
    }

    public String getOperationId() {
        return operationId;
    }

    public Origin getOrigin() {
        return origin;
    }

    String previousMdcValue(String key) {
        return previousMdc.get(key);
    }

    public int getNodeCount() {
        return nodeCount;
    }

    public void incrementNodeCount() {
        nodeCount++;
    }

    public String getTraceId() {
        return traceId;
    }

    public String getUser() {
        return user;
    }

    public String getSessionId() {
        return sessionId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void addMdcKey(String key) {
        if (!mdcKeysAdded.contains(key)) {
            mdcKeysAdded.add(key);
        }
    }

    public List<String> getMdcKeysAdded() {
        return mdcKeysAdded;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
        this.errorDetails = null;
        this.occurrence = null;
    }

    void recordFailure(Throwable failure) {
        occurrence = ErrorOccurrences.identify(failure, traceId);
        try {
            errorDetails = ErrorDetails.capture(failure);
            errorMessage = errorDetails.summary();
        } catch (RuntimeException ignored) {
            // A custom Throwable must not replace the application's original failure.
            errorMessage = failure.getClass().getName();
            errorDetails = null;
        }
    }

    ErrorOccurrences.Reference occurrence() {
        return occurrence;
    }

    void openCorrelation() {
        correlation = ErrorOccurrences.openOperation(operationId, traceId);
    }

    void closeCorrelation() {
        if (correlation != null) {
            correlation.close();
            correlation = null;
        }
    }

    ErrorDetails errorDetails() {
        return errorDetails;
    }

    public int getDroppedFrames() {
        return droppedFrames;
    }

    public void incrementDroppedFrames() {
        droppedFrames++;
    }

    public EventType getEventType() {
        return eventType;
    }

    public void setEventType(EventType eventType) {
        this.eventType = eventType;
    }

    /** true — операция выполняется в окне L2-трассировки (детальный сбор). */
    public boolean isTraceActive() {
        return traceActive;
    }

    public void setTraceActive(boolean traceActive) {
        this.traceActive = traceActive;
    }

    public void recordContext(String key, String value) {
        if (value != null) {
            context.put(key, value);
        }
    }

    public String getContextValue(String key) {
        return context.get(key);
    }

    public void countSql(String normalizedSql) {
        sqlCounts.merge(normalizedSql, 1, Integer::sum);
    }

    /** N+1-эвристика: один и тот же нормализованный SQL >= threshold раз за операцию. */
    public boolean isN1(int threshold) {
        for (int count : sqlCounts.values()) {
            if (count >= threshold) {
                return true;
            }
        }
        return false;
    }

    /**
     * Накопитель field-level аудита для записи (создаётся по требованию,
     * ключ entity#id — дедупликация событий одного flush в одной записи).
     */
    public FieldAuditAccumulator fieldAudit(String entity, String entityId) {
        return fieldAuditChanges.computeIfAbsent(entity + "#" + entityId,
                k -> new FieldAuditAccumulator(entity, entityId));
    }

    /** Забрать накопленные изменения (и очистить) — для FieldAuditOperationHandler. */
    public Map<String, FieldAuditAccumulator> takeFieldAudit() {
        if (fieldAuditChanges.isEmpty()) {
            return Map.of();
        }
        Map<String, FieldAuditAccumulator> snapshot = Map.copyOf(fieldAuditChanges);
        fieldAuditChanges.clear();
        return snapshot;
    }
}
