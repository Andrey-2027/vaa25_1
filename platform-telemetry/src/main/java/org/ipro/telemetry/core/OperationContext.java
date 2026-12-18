package org.ipro.telemetry.core;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.FailureKind;
import org.ipro.telemetry.api.OperationScope;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.SessionKeys;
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
    private final Object admission = new Object();
    private boolean acceptingRoots = true;
    private int activeRoots;

    /**
     * Совместимый диагностический accessor последней завершённой операции.
     * Аудит не использует его для корреляции: поток может выполнять другую транзакцию.
     */
    private static final ThreadLocal<String> lastCompletedTraceId = new ThreadLocal<>();
    private static final ThreadLocal<String> lastCompletedOperationId = new ThreadLocal<>();

    static String lastCompletedOperationId() {
        return lastCompletedOperationId.get();
    }

    /** traceId последней завершённой операции потока (null — операции не было). */
    public static String lastCompletedTraceId() {
        return lastCompletedTraceId.get();
    }

    private final PerfCounterStore counterStore;
    private final UserContext userContext;
    private final OperationCompletionHandler completionHandler;
    private final int frameLimit;
    private final Supplier<Origin> origin;
    private final org.ipro.telemetry.api.TraceLimits traceLimits;
    private final boolean sqlSummaryEnabled;
    private final LocalPresenceRegistry presence;
    private org.ipro.telemetry.api.TraceService traceService;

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
        this(counterStore, userContext, completionHandler, frameLimit, origin, traceLimits, true);
    }

    public OperationContext(PerfCounterStore counterStore, UserContext userContext,
                            OperationCompletionHandler completionHandler, int frameLimit, Origin origin,
                            org.ipro.telemetry.api.TraceLimits traceLimits, boolean sqlSummaryEnabled) {
        this(origin == null ? Operation::defaultOrigin : () -> origin, counterStore, userContext, completionHandler,
                frameLimit, traceLimits, sqlSummaryEnabled, null);
    }

    public OperationContext(TelemetryRunIdentity identity, PerfCounterStore counterStore, UserContext userContext,
                            OperationCompletionHandler completionHandler, int frameLimit,
                            org.ipro.telemetry.api.TraceLimits traceLimits, boolean sqlSummaryEnabled) {
        this(identity, counterStore, userContext, completionHandler, frameLimit, traceLimits, sqlSummaryEnabled, null);
    }

    public OperationContext(TelemetryRunIdentity identity, PerfCounterStore counterStore, UserContext userContext,
                            OperationCompletionHandler completionHandler, int frameLimit,
                            org.ipro.telemetry.api.TraceLimits traceLimits, boolean sqlSummaryEnabled,
                            LocalPresenceRegistry presence) {
        this(identity::origin, counterStore, userContext, completionHandler, frameLimit, traceLimits,
                sqlSummaryEnabled, presence);
    }

    public OperationContext(TelemetryRunIdentity identity, PerfCounterStore counterStore, UserContext userContext,
                            OperationCompletionHandler completionHandler, int frameLimit,
                            org.ipro.telemetry.api.TraceLimits traceLimits, boolean sqlSummaryEnabled,
                            LocalPresenceRegistry presence, org.ipro.telemetry.api.TraceService traceService) {
        this(identity, counterStore, userContext, completionHandler, frameLimit, traceLimits, sqlSummaryEnabled, presence);
        this.traceService = traceService;
    }

    private OperationContext(Supplier<Origin> origin, PerfCounterStore counterStore, UserContext userContext,
                             OperationCompletionHandler completionHandler, int frameLimit,
                             org.ipro.telemetry.api.TraceLimits traceLimits, boolean sqlSummaryEnabled,
                             LocalPresenceRegistry presence) {
        this.counterStore = counterStore;
        this.userContext = userContext;
        this.completionHandler = completionHandler;
        this.frameLimit = frameLimit;
        this.origin = origin;
        this.traceLimits = java.util.Objects.requireNonNull(traceLimits);
        this.sqlSummaryEnabled = sqlSummaryEnabled;
        this.presence = presence;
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
        if (frames == null || frames.isEmpty()) {
            if (!admitRoot()) return null;
            try {
                return openRoot(name);
            } catch (RuntimeException | Error failure) {
                releaseRoot();
                throw failure;
            }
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

    private Operation openRoot(String name) {
        SqlTimingBridge.clearThreadState();
        lastCompletedTraceId.remove();
        lastCompletedOperationId.remove();
        String incomingTraceId = MDC.get(MdcKeys.TRACE_ID);
        String traceId = incomingTraceId != null ? incomingTraceId : newTraceId();
        Operation operation = new Operation(name, traceId, userContext.currentUsername(),
                null, origin(), traceLimits, sqlSummaryEnabled, SessionKeys.current());
        if (traceService != null && traceService.addressedTracingEnabled()) {
            operation.selectTraceWindow(traceService.effectiveWindow(operation.getUser(),
                    UUID.fromString(operation.getOrigin().runId()), operation.sessionKey()));
        } else operation.setTraceActive("1".equals(MDC.get(MdcKeys.TRACE)));
        Deque<Frame> frames = new ArrayDeque<>();
        frames.push(operation);
        stack.set(frames);
        currentOperation.set(operation);
        try {
            putContext(MdcKeys.TRACE_ID, operation.getTraceId());
            putContext(MdcKeys.USER, operation.getUser());
            putContext(MdcKeys.OPERATION, name);
            putContext(MdcKeys.OPERATION_ID, operation.getOperationId());
            putOriginContext(operation, MdcKeys.SESSION, null);
            var sessionKey = operation.sessionKey();
            putOriginContext(operation, MdcKeys.SESSION_KEY, sessionKey == null ? null : sessionKey.toString());
            putOriginContext(operation, MdcKeys.INSTANCE_ID, operation.getOrigin().instanceId());
            putOriginContext(operation, MdcKeys.RUN_ID, operation.getOrigin().runId());
            putOriginContext(operation, MdcKeys.BUILD, operation.getOrigin().build());
            operation.openCorrelation();
            if (presence != null) {
                presence.rootStarted(sessionKey, operation.getOperationId(), name, operation.startNanos());
            }
            FieldAuditCorrelation.participate(operation);
            return operation;
        } catch (RuntimeException | Error failure) {
            stack.remove();
            currentOperation.remove();
            clearMdc(operation);
            operation.closeCorrelation();
            throw failure;
        }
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
            boolean admittedHere = currentOperation.get() == operation;
            if (admittedHere) FieldAuditCorrelation.participate(operation);
            Scope scope = operation.getName().startsWith("listPage:") ? Scope.LIST_PAGE
                    : operation.getEventType() == EventType.ACTION ? Scope.ACTION : Scope.SERVICE;
            try {
                try {
                    if (failure != null) {
                        operation.recordFailure(failure);
                    }
                    if (frames != null && !frames.isEmpty()) {
                        operation.addLimitation("UNBALANCED_FRAMES");
                    }
                    recordFrame(frame, durationNanos, scope);
                } finally {
                    if (admittedHere && presence != null) {
                        boolean slow = !"selfTest".equals(operation.getContextValue("measurementKind"))
                                && counterStore.isSlow(scope, durationNanos);
                        var occurrence = operation.occurrence();
                        presence.rootFinished(operation.getOperationId(), durationNanos, slow,
                                operation.failureKind() == FailureKind.UNEXPECTED && occurrence != null
                                        ? occurrence.occurrenceId() : null);
                    }
                    stack.remove();
                    currentOperation.remove();
                    SqlTimingBridge.clearThreadState();
                    clearMdc(operation);
                }
                lastCompletedTraceId.set(operation.getTraceId());
                lastCompletedOperationId.set(operation.getOperationId());
                completionHandler.onOperationComplete(operation);
            } finally {
                try {
                    operation.closeCorrelation();
                } finally {
                    if (admittedHere) releaseRoot();
                }
            }
        } else {
            recordFrame(frame, durationNanos, Scope.SERVICE);
        }
    }

    private boolean admitRoot() {
        synchronized (admission) {
            if (!acceptingRoots) return false;
            activeRoots++;
            return true;
        }
    }

    private void releaseRoot() {
        synchronized (admission) {
            if (--activeRoots == 0) admission.notifyAll();
        }
    }

    void startAccepting() {
        synchronized (admission) {
            acceptingRoots = true;
        }
    }

    int stopAcceptingAndWait(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (admission) {
            acceptingRoots = false;
            long remaining;
            while (activeRoots != 0 && (remaining = deadline - System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.timedWait(admission, remaining);
            }
            return activeRoots;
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
        return origin.get();
    }

    private void putOriginContext(Operation operation, String key, String value) {
        if (value != null) {
            putContext(key, value);
        } else if (operation.previousMdcValue(key) != null) {
            MDC.remove(key);
            operation.addMdcKey(key);
        }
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
                frame.measurementContext().forEach(this::putContext);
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
