-- DG2-17.6.1. Apply before enabling session-termination, with the agreed offline deployment procedure.
-- No FK to the operational registry: commands survive disappearance/retention of their addressees.
BEGIN;
CREATE TABLE IF NOT EXISTS diag_command (
    command_id uuid PRIMARY KEY,
    command_type varchar(32) NOT NULL,
    protocol_version integer NOT NULL CHECK (protocol_version > 0),
    target_run_id uuid NOT NULL,
    target_session_key uuid NOT NULL,
    target_user_id varchar(64) NOT NULL CHECK (length(trim(target_user_id)) > 0),
    requested_by varchar(64) NOT NULL CHECK (length(trim(requested_by)) > 0),
    requested_by_session_key uuid,
    reason varchar(500) NOT NULL CHECK (length(trim(reason)) > 0),
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    state varchar(12) NOT NULL DEFAULT 'PENDING',
    completed_at timestamp with time zone,
    applied_at timestamp with time zone,
    result_code varchar(64),
    result_message varchar(512),
    CONSTRAINT ck_diag_command_type CHECK (command_type = 'TERMINATE_SESSION'),
    CONSTRAINT ck_diag_command_deadline CHECK (expires_at > created_at),
    CONSTRAINT ck_diag_command_state CHECK (state IN ('PENDING','DONE','FAILED','EXPIRED','UNSUPPORTED')),
    CONSTRAINT ck_diag_command_result CHECK (
        (state = 'PENDING' AND completed_at IS NULL AND applied_at IS NULL AND result_code IS NULL AND result_message IS NULL)
        OR (state <> 'PENDING' AND completed_at IS NOT NULL AND result_code IS NOT NULL AND length(trim(result_code)) > 0
            AND (applied_at IS NULL OR state = 'DONE'))
    )
);
-- An elapsed deadline never releases a PENDING command: only the owner can prove non-application.
CREATE UNIQUE INDEX IF NOT EXISTS uq_diag_command_pending_termination
    ON diag_command(target_run_id,target_session_key)
    WHERE command_type = 'TERMINATE_SESSION' AND state = 'PENDING';
CREATE INDEX IF NOT EXISTS ix_diag_command_owner_pending
    ON diag_command(target_run_id,created_at,command_id) WHERE state = 'PENDING';
COMMIT;
