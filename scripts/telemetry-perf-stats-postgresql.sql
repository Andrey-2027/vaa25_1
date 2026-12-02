-- Bring existing L0 aggregates up to the schema expected by ddl-auto=validate.
ALTER TABLE perf_stats
    ADD COLUMN IF NOT EXISTS metrics_version integer,
    ADD COLUMN IF NOT EXISTS metric_scope varchar(16),
    ADD COLUMN IF NOT EXISTS threshold_ms bigint,
    ADD COLUMN IF NOT EXISTS slow_count bigint,
    ADD COLUMN IF NOT EXISTS error_count bigint,
    ADD COLUMN IF NOT EXISTS own_total_ms double precision,
    ADD COLUMN IF NOT EXISTS window_end timestamp with time zone,
    ADD COLUMN IF NOT EXISTS partial_window boolean,
    ADD COLUMN IF NOT EXISTS instance_id varchar(255),
    ADD COLUMN IF NOT EXISTS run_id varchar(255),
    ADD COLUMN IF NOT EXISTS build varchar(255);
