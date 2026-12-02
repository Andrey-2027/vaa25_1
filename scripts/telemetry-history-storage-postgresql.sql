-- DG2-06.8. Apply before starting the upgraded writer/readers.
-- Cumulative and repeatable: also covers installations without DG2-06.3 label columns.
-- Do not backfill labels from business tables or assign a format version to existing rows.
-- No DEFAULT: old writers omitting these columns must continue to produce NULL.
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS record_code varchar(200);
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS record_name varchar(500);
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS payload_version integer;
