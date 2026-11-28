package org.ipro.telemetry.core;

/**
 * Мост между классами, инстанцируемыми Hibernate (SessionEventListener,
 * StatementInspector — только public no-arg конструктор, без Spring),
 * и бином {@link OperationContext}. Статическое поле выставляется
 * авто-конфигурацией при старте.
 */
public final class SqlTimingBridge {

    private static volatile OperationContext operationContext;

    /**
     * Legacy compatibility buffer. Prepared text is not execution identity;
     * the collector uses the actual execution event instead.
     */
    private static final ThreadLocal<String> lastStatement = new ThreadLocal<>();
    private static final ThreadLocal<java.util.Deque<JdbcExecution.MonitorToken>> executions = new ThreadLocal<>();

    private SqlTimingBridge() {
    }

    public static void setOperationContext(OperationContext context) {
        operationContext = context;
    }

    public static OperationContext operationContext() {
        return operationContext;
    }

    public static Operation currentOperation() {
        OperationContext context = operationContext;
        return context == null ? null : context.currentOperation();
    }

    public static Frame currentFrame() {
        OperationContext context = operationContext;
        return context == null ? null : context.currentFrame();
    }

    public static void setLastStatement(String sql) {
        lastStatement.set(sql);
    }

    /** Забрать SQL-текст последнего подготовленного стейтмента (и очистить). */
    public static String takeLastStatement() {
        String sql = lastStatement.get();
        lastStatement.remove();
        return sql;
    }

    static org.hibernate.event.monitor.spi.DiagnosticEvent monitorStart(
            org.hibernate.event.monitor.spi.DiagnosticEvent delegate, boolean batch) {
        Operation operation = currentOperation();
        if (!TelemetryGuard.isEnabled() || TelemetryGuard.isInsideLogging()
                || operation == null || !operation.isTraceActive()) return delegate;
        var token = new JdbcExecution.MonitorToken(delegate, operation, batch);
        var stack = executions.get();
        if (stack == null) { stack = new java.util.ArrayDeque<>(); executions.set(stack); }
        stack.push(token);
        return token;
    }

    static void monitorEnd(org.hibernate.event.monitor.spi.DiagnosticEvent event, String sql) {
        if (!(event instanceof JdbcExecution.MonitorToken token)) return;
        try { token.complete(sql); }
        finally {
            var stack = executions.get();
            if (stack != null) { stack.remove(token); if (stack.isEmpty()) executions.remove(); }
        }
    }

    static JdbcExecution executionStart(boolean batch, long now) {
        OperationContext context = operationContext;
        if (context == null) return JdbcExecution.IGNORED;
        Frame frame = context.currentFrame();
        Operation operation = context.currentOperation();
        if (!TelemetryGuard.isEnabled() || TelemetryGuard.isInsideLogging() || frame == null || operation == null)
            return JdbcExecution.IGNORED;
        var execution = new JdbcExecution(context, operation, frame, now, batch, operation.isTraceActive());
        var stack = executions.get();
        var token = stack == null ? null : stack.peek();
        if (token != null && token.operation == operation && token.batch == batch && token.execution == null)
            execution.attach(token);
        return execution;
    }

    static void clearThreadState() { lastStatement.remove(); executions.remove(); }
}
