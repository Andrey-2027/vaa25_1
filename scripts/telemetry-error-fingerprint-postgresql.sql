-- Apply before starting the updated application with ddl-auto=validate.
ALTER TABLE operation_log
    ADD COLUMN IF NOT EXISTS operation_id VARCHAR(64),
    ADD COLUMN IF NOT EXISTS occurrence_id VARCHAR(64),
    ADD COLUMN IF NOT EXISTS occurred_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN IF NOT EXISTS instance_id VARCHAR(256),
    ADD COLUMN IF NOT EXISTS run_id VARCHAR(256),
    ADD COLUMN IF NOT EXISTS build VARCHAR(256),
    ADD COLUMN IF NOT EXISTS fingerprint_version INTEGER,
    ADD COLUMN IF NOT EXISTS fingerprint VARCHAR(64),
    ADD COLUMN IF NOT EXISTS fingerprint_limited BOOLEAN;

CREATE INDEX IF NOT EXISTS idx_operation_log_operation_id ON operation_log (operation_id);
CREATE INDEX IF NOT EXISTS idx_operation_log_occurrence_id ON operation_log (occurrence_id);
CREATE INDEX IF NOT EXISTS idx_operation_log_fingerprint ON operation_log (fingerprint_version, fingerprint, occurred_at);
CREATE INDEX IF NOT EXISTS idx_operation_log_occurred_at ON operation_log (occurred_at);
