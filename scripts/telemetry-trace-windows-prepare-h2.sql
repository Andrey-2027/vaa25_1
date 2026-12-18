-- DG2-17.5.1, phase A. H2 auxiliary profile: COLLATION OFF, exact VARCHAR_CASESENSITIVE keys.
-- H2 DDL commits implicitly; run migrations with writers stopped and a backup available.
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS scope_type varchar(7);
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS scope_key varchar_caseSensitive(128);
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS window_id uuid;
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS run_id uuid;
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS session_key uuid;
ALTER TABLE operation_log ADD COLUMN IF NOT EXISTS trace_window_id uuid;
