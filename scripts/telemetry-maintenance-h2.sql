-- DG2-17-6A.1, auxiliary H2. DDL auto-commits; apply offline with a backup.
-- Run migrations once per database. Runtime readers never create or repair this row.
-- INSERT-if-absent deliberately avoids MERGE KEY, which could reopen a blocked installation.
CREATE TABLE IF NOT EXISTS diag_maintenance (
    policy_id smallint PRIMARY KEY CHECK (policy_id = 1),
    mode varchar(16) NOT NULL CHECK (mode IN ('OPEN', 'LOGIN_BLOCKED')),
    version bigint NOT NULL CHECK (version > 0),
    changed_by varchar(64) NOT NULL CHECK (length(trim(changed_by)) > 0),
    changed_at timestamp(6) with time zone NOT NULL,
    reason varchar(500) NOT NULL CHECK (length(trim(reason)) > 0)
);
-- This actor describes schema initialization, not an authenticated administrator.
INSERT INTO diag_maintenance(policy_id,mode,version,changed_by,changed_at,reason)
SELECT 1,'OPEN',1,'SYSTEM:MIGRATION',CURRENT_TIMESTAMP(6),'Initial installation'
WHERE NOT EXISTS (SELECT 1 FROM diag_maintenance WHERE policy_id=1);
