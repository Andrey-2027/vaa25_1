-- DG2-17.5.1, phase A: additive preparation, before the new TRACE writer.
-- Does not enable SESSION TRACE. Legacy writers remain usable in this phase.
-- Run in the application's schema. Apply finalize only after ALL writers are upgraded/stopped.
BEGIN;

ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS scope_type varchar(7);
-- Exact, case-sensitive scope identity, independent of the database's default collation.
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS scope_key varchar(128) COLLATE "C";
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS window_id uuid;
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS run_id uuid;
ALTER TABLE trace_settings ADD COLUMN IF NOT EXISTS session_key uuid;

-- No backfill/FK/index: historical traces keep NULL; index follows the measured query in 17.5.4.
ALTER TABLE operation_log ADD COLUMN IF NOT EXISTS trace_window_id uuid;

COMMIT;
