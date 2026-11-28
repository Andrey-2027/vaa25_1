package org.ipro.telemetry.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;

import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.OperationScope;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.UserContext;
import org.ipro.telemetry.core.PerfCounterStore.Scope;
import org.slf4j.MDC;

/**
 * Контекст выполняемой операции. ThreadLocal-стек фреймов:
 * «первый вход побеждает» — операция стартует только при пустом стеке,
 * все последующие сервисные вызовы становятся фреймами внутри неё.
 * <p>
 * Внутри записи событий (см. {@link TelemetryGuard}) аспект фреймы не создаёт —
 * иначе журнал логировал бы сам себя.
 */
public final class OperationContext {

    private final ThreadLocal<Deque<Frame>> stack = new ThreadLocal<>();
    private final ThreadLocal<Operation> currentOperation = new ThreadLocal<>();

    /**
     * traceId последней завершённой операции потока. Нужен событиям, которые
     * срабатывают ПОСЛЕ финализации операции: flush сущностей в UI-потоке
     * происходит при коммите транзакции (после очистки MDC) — поле аудита
     * обязано сохранить привязку к traceId.
     */
    private static final ThreadLocal<String> lastCompletedTraceId = new ThreadLocal<>();

    /** traceId последней завершённой операции потока (null — операции не было). */
    public static String lastCompletedTraceId() {
        return lastCompletedTraceId.get();
    }

    private final PerfCounterStore counterStore;
    private final UserContext userContext;
    private final OperationCompletionHandler completionHandler;
    private final int frameLimit;
    private final Origin origin;
    private final org.ipro.telemetry.api.TraceLimits traceLimits;

    public OperationContext(PerfCounterStore counterStore,
                            UserContext userContext,
                            OperationCompletionHandler completionHandler,
                            int frameLimit) {
        this(counterStore, userContext, completionHandler, frameLimit, Operation.defaultOrigin());
    }

    public OperationContext(PerfCounterStore counterStore,
                            UserContext userContext,
                            OperationCompletionHandler completionHandler,
                            int frameLimit,
                            Origin origin) {
        this(counterStore, userContext, completionHandler, frameLimit, origin, org.ipro.telemetry.api.TraceLimits.DEFAULT);
    }

    public OperationContext(PerfCounterStore counterStore, UserContext userContext,
                            OperationCompletionHandler completionHandler, int frameLimit, Origin origin,
                            org.ipro.telemetry.api.TraceLimits traceLimits) {
        this.counterStore = counterStore;
        this.userContext = userContext;
        this.completionHandler = completionHandler;
        this.frameLimit = frameLimit;
        this.origin = origin;
        this.traceLimits = java.util.Objects.requireNonNull(traceLimits);
    }

    /**
     * Начать фрейм (или операцию, если стек пуст). null — телеметрия
     * выключена/активен guard/превышен лимит узлов дерева.
     */
    public Frame beginFrame(String name) {
        if (!TelemetryGuard.isEnabled() || TelemetryGuard.isInsideLogging()) {
            return null;
        }
        Deque<Frame> frames = stack.get();
        if (frames == null) {
            frames = new ArrayDeque<>();
            stack.set(frames);
        }

        if (frames.isEmpty()) {
            SqlTimingBridge.clearThreadState();
            lastCompletedTraceId.remove();
            String incomingTraceId = MDC.get(MdcKeys.TRACE_ID);
            String traceId = incomingTraceId != null ? incomingTraceId : newTraceId();
            Operation operation = new Operation(
                    name,
                    traceId,
                    userContext.currentUsername(),
                    MDC.get(MdcKeys.SESSION), origin(), traceLimits);
            operation.setTraceActive("1".equals(MDC.get(MdcKeys.TRACE)));
            currentOperation.set(operation);
            putContext(MdcKeys.TRACE_ID, operation.getTraceId());
            putContext(MdcKeys.USER, operation.getUser());
            putContext(MdcKeys.OPERATION, name);
            putContext(MdcKeys.OPERATION_ID, operation.getOperationId());
            putContext(MdcKeys.INSTANCE_ID, operation.getOrigin().instanceId());
            putContext(MdcKeys.RUN_ID, operation.getOrigin().runId());
            putContext(MdcKeys.BUILD, operation.getOrigin().build());
            frames.push(operation);
            operation.openCorrelation();
            return operation;
        }

        Operation operation = currentOperation.get();
        if (operation.getNodeCount() >= frameLimit) {
            operation.incrementDroppedFrames();
            frames.peek().addLimitation("FRAME_LIMIT");
            return null;
        }

        Frame frame = new Frame(name);
        frames.peek().addChild(frame);
        frames.push(frame);
        operation.incrementNodeCount();
        return frame;
    }

    /**
     * Завершить фрейм. Для корневого фрейма — финализация операции:
     * агрегаты L0, обработчик завершения, очистка MDC.
     */
    public void endFrame(Frame frame, long durationNanos, Throwable failure) {
        if (frame == null || frame.finished()) {
            return;
        }
        frame.setDurationNanos(durationNanos);
        if (failure != null) {
            frame.setFailed(true);
        }

        Deque<Frame> frames = stack.get();
        if (frames != null && !frames.isEmpty() && frames.peek() == frame) {
            frames.pop();
        } else {
            frame.addLimitation("UNBALANCED_FRAMES");
        }

        if (frame instanceof Operation operation) {
            try {
                try {
                    if (failure != null) {
                        operation.recordFailure(failure);
                    }
                    if (frames != null && !frames.isEmpty()) {
                        operation.addLimitation("UNBALANCED_FRAMES");
                    }
                    Scope scope = operation.getName().startsWith("listPage:") ? Scope.LIST_PAGE
                            : operation.getEventType() == EventType.ACTION ? Scope.ACTION : Scope.SERVICE;
                    recordFrame(frame, durationNanos, scope);
                } finally {
                    stack.remove();
                    currentOperation.remove();
                    SqlTimingBridge.clearThreadState();
                    clearMdc(operation);
                }
                lastCompletedTraceId.set(operation.getTraceId());
                completionHandler.onOperationComplete(operation);
            } finally {
                operation.closeCorrelation();
            }
        } else {
            recordFrame(frame, durationNanos, Scope.SERVICE);
        }
    }

    private void recordFrame(Frame frame, long durationNanos, Scope scope) {
        counterStore.record(scope, frame.getName(), durationNanos,
                scope == Scope.SERVICE ? frame.ownTimeForAggregate() : null, frame.isFailed());
    }

    void recordJdbc(Frame owner, long durationNanos) {
        // The Hibernate callbacks provide timing, but do not report the execution outcome.
        counterStore.record(Scope.SQL, owner.getName(), durationNanos, null, null);
    }

    public Origin origin() {
        return origin == null ? Operation.defaultOrigin() : origin;
    }

    private void clearMdc(Operation operation) {
        for (String key : operation.getMdcKeysAdded()) {
            String previous = operation.previousMdcValue(key);
            if (previous == null) {
                MDC.remove(key);
            } else {
                MDC.put(key, previous);
            }
        }
    }

    /** Положить ключ в MDC и запомнить его в операции для очистки. */
    public void putContext(String key, String value) {
        Operation operation = currentOperation.get();
        if (operation != null && value != null) {
            MDC.put(key, value);
            operation.addMdcKey(key);
            operation.recordContext(key, value);
        }
    }

    /**
     * JSON-снимок сущности — кладётся только в контекст операции
     * (не в MDC, чтобы не раздувать строки журнала).
     */
    public void putEntityData(String entityData) {
        Operation operation = currentOperation.get();
        if (operation != null && entityData != null) {
            operation.recordContext(MdcKeys.ENTITY_DATA, entityData);
        }
    }

    /** Текущая операция потока (null вне операции). */
    public Operation currentOperation() {
        return currentOperation.get();
    }

    /** Текущий фрейм (для привязки SQL-статистики из перехватчиков). */
    public Frame currentFrame() {
        Deque<Frame> frames = stack.get();
        return frames != null && !frames.isEmpty() ? frames.peek() : null;
    }

    /**
     * Явная операция (журнал действий): если стек пуст, создаёт операцию
     * типа ACTION и кладёт контекст в MDC; при активной операции — no-op-скоуп.
     */
    public OperationScope beginOperation(String name) {
        return beginOperation(name, null);
    }

    public OperationScope beginMeasure(String name, Map<String, String> context) {
        Frame frame = beginFrame(name);
        if (frame != null && context != null) {
            frame.measurementContext(context);
            if (frame instanceof Operation) {
                context.forEach(this::putContext);
            }
        }
        return new OperationScopeImpl(this, frame);
    }

    public OperationScope beginOperation(String name, Map<String, String> context) {
        Frame frame = beginFrame(name);
        if (frame instanceof Operation operation) {
            operation.setEventType(EventType.ACTION);
            if (context != null) {
                context.forEach(this::putContext);
            }
        }
        return new OperationScopeImpl(this, frame);
    }

    static String newTraceId() {
        return UUID.randomUUID().toString();
    }

    private static final class OperationScopeImpl implements OperationScope {
        private final OperationContext ctx;
        private final Frame frame;
        private boolean closed;

        private OperationScopeImpl(OperationContext ctx, Frame frame) {
            this.ctx = ctx;
            this.frame = frame;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (frame != null) {
                ctx.endFrame(frame, frame.elapsedNanos(), null);
            }
        }

        @Override
        public void fail(Throwable t) {
            if (frame != null) {
                frame.setFailed(true);
                if (frame instanceof Operation operation) {
                    operation.recordFailure(t);
                }
            }
        }

        @Override
        public boolean isActive() {
            return frame instanceof Operation;
        }
    }
}
