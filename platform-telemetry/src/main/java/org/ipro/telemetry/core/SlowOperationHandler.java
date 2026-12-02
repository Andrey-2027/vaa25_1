package org.ipro.telemetry.core;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.FailureKind;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.TelemetryEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Обработчик завершения операций (L1).
 * <ul>
 *   <li>ACTION-операции (явные: формы, security не тут) пишутся в журнал
 *       ВСЕГДА — это журнал действий пользователя (1С-стиль); уровень
 *       INFO (успех) / WARN (аномалия) / ERROR (ошибка).</li>
 *   <li>PERF_METHOD-операции (AOP-перехват) — только при аномалии
 *       (медленно/ошибка/dropped-фреймы/N+1), уровень WARN/ERROR.</li>
 * </ul>
 * В payload_json — дерево фреймов; entity/entityId берутся из контекста
 * операции.
 */
public final class SlowOperationHandler implements OperationCompletionHandler {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.operation");

    private final long methodThresholdMs;
    private final long actionThresholdMs;
    private final int n1Threshold;
    private final EventSink sink;

    public SlowOperationHandler(long methodThresholdMs, int n1Threshold, EventSink sink) {
        this(methodThresholdMs, methodThresholdMs, n1Threshold, sink);
    }

    public SlowOperationHandler(long methodThresholdMs, long actionThresholdMs, int n1Threshold, EventSink sink) {
        this.methodThresholdMs = methodThresholdMs;
        this.actionThresholdMs = actionThresholdMs;
        this.n1Threshold = n1Threshold;
        this.sink = sink;
    }

    @Override
    public void onOperationComplete(Operation operation) {
        if (operation.failureKind() == FailureKind.CLIENT_ABORT) return;
        if (operation.accessDenial() != null) {
            new SecurityEventLogger(sink).recordDenial(operation.accessDenial(), operation.occurrence(), operation.getUser(),
                    operation.getContextValue(MdcKeys.ENTITY), operation.getContextValue(MdcKeys.ENTITY_ID));
        }
        double durationMs = operation.getDurationNanos() / 1_000_000.0;
        boolean n1 = operation.isN1(n1Threshold);
        String error = operation.getErrorMessage();
        boolean isAction = operation.getEventType() == EventType.ACTION;
        boolean selfTest = "selfTest".equals(operation.getContextValue("measurementKind"));
        long threshold = isAction || operation.getName().startsWith("listPage:")
                ? actionThresholdMs : methodThresholdMs;

        boolean anomaly = error != null
                || operation.getDroppedFrames() > 0
                || (!selfTest && durationMs >= threshold)
                || n1;
        if (!isAction && !anomaly) {
            return;
        }

        String level = error != null && operation.failureKind() == FailureKind.UNEXPECTED ? "ERROR"
                : anomaly ? "WARN" : "INFO";
        OperationDetails details = OperationDetailsCalculator.calculate(operation);
        String treeJson = TreeJsonRenderer.render(details, false, operation);
        TelemetryEvent event = new TelemetryEvent(
                operation.getEventType(),
                level,
                operation.getStartedAt(),
                Math.round(durationMs),
                operation.getTraceId(),
                operation.getUser(),
                null,
                operation.getName(),
                operation.getContextValue(MdcKeys.ENTITY),
                operation.getContextValue(MdcKeys.ENTITY_ID),
                details.root().sql().count(),
                details.root().sql().count() == 0 ? null : Math.round(details.root().sql().totalMs()),
                n1,
                error,
                treeJson,
                operation.sessionKey());
        if (error != null) {
            sink.acceptDurable(event);
        } else {
            sink.accept(event);
        }

        if (sink.isNoop() || anomaly) {
            logLine(operation, durationMs, details.root().sql().count(), anomaly, n1, error,
                    sink.isNoop() ? "\n" + TreeRenderer.render(operation) : "");
        }
    }

    private void logLine(Operation operation, double durationMs, int sqlCount, boolean anomaly, boolean n1,
                         String error, String tree) {
        String suffix = String.format("op=%s user=%s traceId=%s duration=%.2f ms sql=%d",
                operation.getName(), operation.getUser(), operation.getTraceId(),
                durationMs, sqlCount);
        if (n1) {
            suffix += " N+1";
        }
        if (error != null && operation.failureKind() == FailureKind.UNEXPECTED) {
            log.error("{} error={}{}", suffix, error, tree);
        } else if (error != null) {
            log.warn("{} outcome={} detail={}{}", suffix, operation.failureKind(), error, tree);
        } else if (!anomaly) {
            log.info("{}{}", suffix, tree);
        } else {
            log.warn("{} droppedFrames={}{}", suffix, operation.getDroppedFrames(), tree);
        }
    }
}
