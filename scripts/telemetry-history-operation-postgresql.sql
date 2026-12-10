-- DG2-13.7: run before deploying the writer/reader. Legacy identities remain NULL.
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS operation_id varchar(64);
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS instance_id varchar(256);
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS run_id varchar(256);
