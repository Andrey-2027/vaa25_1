-- DG2-06.3. Apply before starting the upgraded writer; safe to apply repeatedly.
-- Existing rows retain NULL: historical names must not be inferred from current business data.
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS record_code varchar(200);
ALTER TABLE entity_change_log ADD COLUMN IF NOT EXISTS record_name varchar(500);
