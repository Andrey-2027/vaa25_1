-- Apply before starting the updated retention jobs on a shared database.
CREATE TABLE IF NOT EXISTS diag_job_lease (
    job_name varchar(64) PRIMARY KEY,
    owner_run_id varchar(64),
    epoch bigint NOT NULL,
    lease_until timestamp with time zone,
    next_run_at timestamp with time zone,
    last_success_at timestamp with time zone,
    last_deleted integer NOT NULL,
    last_error varchar(128)
);

INSERT INTO diag_job_lease (job_name, epoch, last_deleted)
VALUES ('journal-retention', 0, 0), ('trace-retention', 0, 0)
ON CONFLICT DO NOTHING;
