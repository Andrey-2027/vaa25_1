-- Applied only by PermissionIntegrationSupport's guarded disposable PostgreSQL context.
CREATE UNIQUE INDEX IF NOT EXISTS ux_access_grant_subject_address
ON access_grant (subject_type, subject_key, dimension, dimension_value_id) NULLS NOT DISTINCT;
