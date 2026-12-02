-- Normalized keys preserve legacy whitespace/empty-key semantics while allowing
-- selective candidate lookup and expansion of witnesses outside the search period.
CREATE INDEX IF NOT EXISTS idx_operation_log_journal_key
    ON operation_log ((NULLIF(TRIM(operation_id),'')),
                      (NULLIF(TRIM(instance_id),'')), (NULLIF(TRIM(run_id),'')));
