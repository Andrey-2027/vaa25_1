package org.ipro.telemetry.core;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.FailureKind;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.TelemetryEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Обработчик завершения операций в окне L2-трассировки: пишет событие
 * EventType.TRACE (payload — полное дерево фреймов с SQL-текстами) в
 * EventSink для хранения в БД. Для нетрассируемых операций — no-op.
 * Постоянные серверные trace-файлы не создаются.
 */
public final class TraceDumpHandler implements OperationCompletionHandler {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.trace");

    private final EventSink sink;
    private final int n1Threshold;

    public TraceDumpHandler(EventSink sink, int n1Threshold) {
        this.sink = sink;
        this.n1Threshold = n1Threshold;
    }

    /** Compatibility constructor; the former directory is ignored, no filesystem access occurs. */
    @Deprecated
    public TraceDumpHandler(EventSink sink, String ignoredTraceDir, int n1Threshold) {
        this(sink, n1Threshold);
    }

    @Override
    public void onOperationComplete(Operation operation) {
        if (!operation.isTraceActive() || operation.failureKind() == FailureKind.CLIENT_ABORT) {
            return;
        }
        try {
            dump(operation);
        } catch (RuntimeException e) {
            log.warn("trace dump failed for {}: {}", operation.getName(), e.toString());
        }
    }

    private void dump(Operation operation) {
        double durationMs = operation.getDurationNanos() / 1_000_000.0;
        OperationDetails details = OperationDetailsCalculator.calculate(operation);
        String json = TreeJsonRenderer.render(details, true, operation);
        sink.accept(new TelemetryEvent(
                EventType.TRACE,
                "INFO",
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
                operation.isN1(n1Threshold),
                null,
                json,
                operation.sessionKey(), operation.getTraceWindow() == null ? null : operation.getTraceWindow().windowId(),
                operation.getTraceWindow() == null ? null : operation.getTraceWindow().traceUntil()));

    }
}
