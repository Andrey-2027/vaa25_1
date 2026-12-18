-- DG2-17.5.4, auxiliary H2 profile (case-sensitive strings, default binary comparison).
-- H2 has no PostgreSQL-style partial index; keep the same leading identity/order columns.
CREATE INDEX IF NOT EXISTS ix_operation_log_session_trace_window
    ON operation_log (session_id, trace_window_id, started_at DESC, id DESC);
