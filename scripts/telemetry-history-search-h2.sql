-- DG2-12.3: explicitly deploy in the history schema using an H2 administrator.
-- The platform-telemetry jar must be visible to the H2 server JVM, not just the JDBC client.
-- No automatic DDL is performed by search/count or during ordinary application startup.
CREATE ALIAS IF NOT EXISTS IPRO_HISTORY_MATCH FOR 'org.ipro.telemetry.core.FieldAuditSearchValues.matches';
-- DG2-12.5: metadata text search uses the same Unicode case mapping as payload search.
CREATE ALIAS IF NOT EXISTS IPRO_HISTORY_CONTAINS FOR 'org.ipro.telemetry.core.FieldAuditSearchValues.containsText';
-- Compact standard/visual metadata filters, with the same Unicode semantics.
CREATE ALIAS IF NOT EXISTS IPRO_HISTORY_LOWER FOR 'org.ipro.telemetry.core.FieldAuditSearchValues.lowerText';
