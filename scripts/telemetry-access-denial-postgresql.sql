-- Apply before starting the updated application with ddl-auto=validate.
ALTER TABLE operation_log ADD COLUMN IF NOT EXISTS diagnostic_code VARCHAR(36);
CREATE INDEX IF NOT EXISTS idx_operation_log_diagnostic_code ON operation_log (diagnostic_code);
