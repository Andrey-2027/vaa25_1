-- DG2-17.5.1, phase B, auxiliary H2 profile (COLLATION OFF).
-- Prerequisites: backup, phase A, ALL writers stopped, new writer ready (17.5.2).
-- H2 DDL auto-commits: inspect duplicates and invalid addresses BEFORE this script.
-- On failure keep the application stopped, repair/restore the backup, then rerun.
UPDATE trace_settings
SET scope_type = CASE WHEN user_id = '*' THEN 'ALL' ELSE 'USER' END,
    scope_key = CASE WHEN user_id = '*' THEN 'ALL' ELSE 'USER:' || user_id END,
    window_id = COALESCE(window_id, random_uuid())
WHERE scope_type IS NULL AND scope_key IS NULL AND run_id IS NULL AND session_key IS NULL;

-- Approved duplicate rule: earliest deadline, then lowest original id; retain the winner's metadata.
DELETE FROM trace_settings WHERE id IN (
    SELECT id FROM (
        SELECT id, row_number() OVER (PARTITION BY scope_key ORDER BY trace_until, id) AS position
        FROM trace_settings WHERE scope_type IN ('USER', 'ALL')
    ) ranked WHERE position > 1
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_trace_settings_scope_key ON trace_settings (scope_key);
ALTER TABLE trace_settings ALTER COLUMN scope_type SET NOT NULL;
ALTER TABLE trace_settings ALTER COLUMN scope_key SET NOT NULL;
ALTER TABLE trace_settings ALTER COLUMN window_id SET NOT NULL;
ALTER TABLE trace_settings DROP CONSTRAINT IF EXISTS ck_trace_settings_scope;
ALTER TABLE trace_settings ADD CONSTRAINT ck_trace_settings_scope CHECK (
    (scope_type = 'ALL' AND scope_key = 'ALL' AND user_id = '*'
        AND run_id IS NULL AND session_key IS NULL)
    OR (scope_type = 'USER' AND scope_key = 'USER:' || user_id AND user_id <> '*'
        AND run_id IS NULL AND session_key IS NULL)
    OR (scope_type = 'SESSION' AND scope_key = 'SESSION:' || CAST(session_key AS varchar(36))
        AND user_id <> '*' AND run_id IS NOT NULL AND session_key IS NOT NULL)
);
