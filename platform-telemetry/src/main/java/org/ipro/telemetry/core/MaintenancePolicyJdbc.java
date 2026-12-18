package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLNonTransientException;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;

/** Internal storage only. The caller owns transaction/isolation, pool/network bounds,
 * authorization and confirmed SECURITY audit. No schema creation, cache or OPEN fallback. */
final class MaintenancePolicyJdbc {
    private final String update;

    MaintenancePolicyJdbc(String databaseNow) {
        update = "UPDATE diag_maintenance SET mode=?,version=version+1,changed_by=?,reason=?,changed_at="
                + databaseNow + " WHERE policy_id=1 AND version=?";
    }

    /** One ordinary read; no lock is retained for subsequent application admission. */
    MaintenancePolicy readRequired(Connection connection, int querySeconds) throws SQLException {
        requireTimeout(querySeconds);
        try (var query = connection.prepareStatement(
                "SELECT mode,version,changed_by,changed_at,reason FROM diag_maintenance WHERE policy_id=1")) {
            query.setQueryTimeout(querySeconds);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new SQLNonTransientException("Required maintenance policy row is missing");
                try {
                    var changedAt = row.getObject("changed_at", OffsetDateTime.class);
                    var policy = new MaintenancePolicy(Mode.valueOf(row.getString("mode")), row.getLong("version"),
                            row.getString("changed_by"), changedAt == null ? null : changedAt.toInstant(),
                            row.getString("reason"));
                    if (row.next()) throw new SQLNonTransientException("Duplicate maintenance policy rows");
                    return policy;
                } catch (IllegalArgumentException | NullPointerException malformed) {
                    throw new SQLNonTransientException("Invalid maintenance policy row", malformed);
                }
            }
        }
    }

    /** Empty means a stale version, never successful admission or an implicit OPEN.
     * The update and returned value belong to the caller's transaction and are not committed here. */
    Optional<MaintenancePolicy> compareAndSet(Connection connection, int querySeconds, long expectedVersion,
                                             Mode mode, String actor, String reason) throws SQLException {
        requireTimeout(querySeconds);
        Objects.requireNonNull(mode, "mode");
        // Validate metadata without supplying a JVM time to the database update.
        new MaintenancePolicy(mode, expectedVersion, actor, java.time.Instant.EPOCH, reason);
        if (connection.getAutoCommit()) {
            throw new IllegalStateException("Maintenance policy changes require a caller-owned transaction");
        }
        try (var query = connection.prepareStatement(update)) {
            query.setQueryTimeout(querySeconds);
            query.setString(1, mode.name());
            query.setString(2, actor);
            query.setString(3, reason);
            query.setLong(4, expectedVersion);
            int changed = query.executeUpdate();
            if (changed != 0 && changed != 1) throw new SQLNonTransientException("Invalid maintenance policy update count");
            var policy = readRequired(connection, querySeconds);
            return changed == 1 ? Optional.of(policy) : Optional.empty();
        }
    }

    private static void requireTimeout(int seconds) {
        if (seconds < 1) throw new IllegalArgumentException("Maintenance query timeout must be positive");
    }
}
