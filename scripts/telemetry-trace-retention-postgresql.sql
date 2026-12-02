-- Narrow index for the hourly TRACE-only cleanup in operation_log.
CREATE INDEX IF NOT EXISTS idx_operation_log_trace_retention
    ON operation_log (started_at) WHERE event_type = 'TRACE';
