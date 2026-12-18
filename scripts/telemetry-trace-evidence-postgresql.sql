-- DG2-17.5.4: chosen after EXPLAIN (ANALYZE, BUFFERS) on 500,001 journal records.
-- Apply after trace-windows prepare, in the installation's maintenance/deployment window.
-- Exact session/window, then one latest header. Payload is intentionally not covered.
CREATE INDEX IF NOT EXISTS ix_operation_log_session_trace_window
    ON operation_log (session_id COLLATE "C", trace_window_id, started_at DESC, id DESC)
    WHERE event_type = 'TRACE';
