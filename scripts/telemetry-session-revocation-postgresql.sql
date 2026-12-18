-- DG2-17.6.2: offline protocol cutover before deployment/enabling session termination.
-- Preserve event timestamps and publication versions; REVOKED becomes CLOSING with its reason.
BEGIN;
LOCK TABLE diag_session IN ACCESS EXCLUSIVE MODE;
UPDATE diag_session SET state='CLOSING',end_reason='REVOKED' WHERE state='REVOKED';
ALTER TABLE diag_session DROP CONSTRAINT IF EXISTS ck_diag_session_state;
ALTER TABLE diag_session ADD CONSTRAINT ck_diag_session_state CHECK (state IN ('ACTIVE','CLOSING','ENDED'));
COMMIT;
