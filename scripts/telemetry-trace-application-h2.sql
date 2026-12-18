-- DG2-17.5.3, auxiliary H2 profile. DDL commits implicitly; use an offline, backed-up installation.
ALTER TABLE diag_session ADD COLUMN IF NOT EXISTS applied_trace_window_id uuid;
ALTER TABLE diag_session ADD COLUMN IF NOT EXISTS applied_trace_until timestamp with time zone;
ALTER TABLE diag_session ADD COLUMN IF NOT EXISTS trace_applied_at timestamp with time zone;
ALTER TABLE diag_session DROP CONSTRAINT IF EXISTS ck_diag_session_trace_application;
ALTER TABLE diag_session ADD CONSTRAINT ck_diag_session_trace_application CHECK (
    (applied_trace_window_id IS NULL AND applied_trace_until IS NULL)
    OR (applied_trace_window_id IS NOT NULL AND applied_trace_until IS NOT NULL)
);
