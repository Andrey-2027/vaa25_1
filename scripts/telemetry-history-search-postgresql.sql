-- DG2-12.2: additive schema preparation for infrequent server-side history search.
-- Existing payload remains the source of field/value matches; no search projection/backfill.
-- Existing ix_ecl_entity and ix_ecl_user continue to support structured filters.
-- This index supports period selection/order, not substring matching inside JSON.
CREATE INDEX IF NOT EXISTS ix_ecl_time_id ON entity_change_log (changed_at, id);
