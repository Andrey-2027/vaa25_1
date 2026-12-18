-- Apply before deploying the registry-capable binaries, including accounting-pilot (ddl-auto=validate).
BEGIN;

CREATE TABLE IF NOT EXISTS diag_instance (
    run_id uuid PRIMARY KEY,
    instance_id varchar(255) NOT NULL,
    kind varchar(4) NOT NULL,
    computer varchar(255) NOT NULL,
    pid bigint NOT NULL,
    port integer,
    build varchar(255),
    protocol_version integer NOT NULL,
    capabilities varchar(512) NOT NULL,
    registered_at timestamp with time zone NOT NULL,
    heartbeat_at timestamp with time zone NOT NULL,
    state varchar(7) NOT NULL,
    ended_at timestamp with time zone,
    queue_depth integer NOT NULL,
    dropped_events bigint NOT NULL,
    write_errors bigint NOT NULL,
    clock_age_ms bigint,
    snapshot_version bigint NOT NULL,
    CONSTRAINT ck_diag_instance_kind CHECK (kind IN ('DEV', 'PROD')),
    CONSTRAINT ck_diag_instance_state CHECK (
        (state = 'UP' AND ended_at IS NULL) OR (state = 'STOPPED' AND ended_at IS NOT NULL)),
    CONSTRAINT ck_diag_instance_version CHECK (snapshot_version > 0)
);

CREATE TABLE IF NOT EXISTS diag_session (
    session_key uuid PRIMARY KEY,
    run_id uuid NOT NULL,
    user_id varchar(64) NOT NULL,
    login_at timestamp with time zone,
    last_action_at timestamp with time zone,
    last_browser_at timestamp with time zone,
    active_form varchar(255),
    running_count integer NOT NULL,
    operation_details varchar(4096),
    slow_count_15m integer,
    error_count_15m integer,
    state varchar(7) NOT NULL,
    state_changed_at timestamp with time zone NOT NULL,
    end_reason varchar(128),
    snapshot_version bigint NOT NULL,
    CONSTRAINT fk_diag_session_run FOREIGN KEY (run_id) REFERENCES diag_instance (run_id),
    CONSTRAINT ck_diag_session_state CHECK (state IN ('ACTIVE', 'CLOSING', 'ENDED')),
    CONSTRAINT ck_diag_session_version CHECK (snapshot_version > 0)
);

-- Nullable for rows written before publication of these fields.
ALTER TABLE diag_instance ADD COLUMN IF NOT EXISTS running_count integer;
ALTER TABLE diag_instance ADD COLUMN IF NOT EXISTS operation_details varchar(4096);
ALTER TABLE diag_session ADD COLUMN IF NOT EXISTS published_at timestamp with time zone;
-- A login before the first clock sample may have an unknowable time after a clock discontinuity.
ALTER TABLE diag_session ALTER COLUMN login_at DROP NOT NULL;

CREATE INDEX IF NOT EXISTS idx_diag_session_run_id ON diag_session (run_id);
CREATE INDEX IF NOT EXISTS idx_diag_session_user_id ON diag_session (user_id);

COMMIT;
