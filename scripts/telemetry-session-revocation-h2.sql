-- DG2-17.6.2, auxiliary H2: DDL commits implicitly. Apply offline with a backup.
-- Existing event times/versions are not changed, including on repeated execution.
UPDATE diag_session SET state='CLOSING',end_reason='REVOKED' WHERE state='REVOKED';
ALTER TABLE diag_session DROP CONSTRAINT IF EXISTS ck_diag_session_state;
ALTER TABLE diag_session ADD CONSTRAINT ck_diag_session_state CHECK (state IN ('ACTIVE','CLOSING','ENDED'));
