package org.ipro.telemetry.core;

import org.hibernate.event.monitor.spi.DiagnosticEvent;

/** One start/end pair owned by the frame captured at JDBC start. */
final class JdbcExecution {
    static final JdbcExecution IGNORED = new JdbcExecution(null, null, null, 0, false, false);
    private final OperationContext context;
    final Operation operation;
    final Frame frame;
    final long start;
    final boolean batch;
    final boolean trace;
    private Long end;
    private MonitorToken token;
    private boolean recorded;

    JdbcExecution(OperationContext context, Operation operation, Frame frame, long start, boolean batch, boolean trace) {
        this.context = context;
        this.operation = operation; this.frame = frame; this.start = start; this.batch = batch; this.trace = trace;
    }

    void attach(MonitorToken value) { token = value; value.execution = this; }

    void end(long now) {
        if (frame == null || end != null) return;
        end = now;
        frame.addSql(now - start);
        context.recordJdbc(frame, now - start);
        recordIfReady();
    }

    private void recordIfReady() {
        if (!trace || end == null || recorded || (token != null && !token.completed)) return;
        recorded = true;
        frame.traceSql(token == null ? null : token.sql, start, end, batch);
    }

    static final class MonitorToken implements DiagnosticEvent {
        final DiagnosticEvent delegate;
        final Operation operation;
        final boolean batch;
        JdbcExecution execution;
        String sql;
        boolean completed;

        MonitorToken(DiagnosticEvent delegate, Operation operation, boolean batch) {
            this.delegate = delegate; this.operation = operation; this.batch = batch;
        }
        void complete(String sql) {
            if (completed) return;
            this.sql = sql; completed = true;
            if (execution != null) execution.recordIfReady();
        }
    }
}
