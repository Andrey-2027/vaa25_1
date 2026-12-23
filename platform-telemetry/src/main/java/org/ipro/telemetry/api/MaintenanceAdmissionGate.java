package org.ipro.telemetry.api;

import java.util.Objects;

/**
 * Narrow login-admission contract backed by the shared {@code diag_maintenance} policy row.
 *
 * <p>Unlike {@link MaintenancePolicyService}, this contract does not require {@code ROLE_ADMIN}
 * and exposes only the admission verdict for a new authentication attempt. Implementations must
 * read the policy directly in {@code READ COMMITTED} without caching, without {@code FOR SHARE},
 * and fail closed ({@link Outcome#UNAVAILABLE}) on any database, schema, timeout, or pool error.</p>
 */
public interface MaintenanceAdmissionGate {

    boolean enabled();

    /**
     * Checks whether a new login is permitted after password and authorities have been verified.
     *
     * <p>When disabled or {@code admin == true}, returns {@link Decision#allow()} without any SQL.</p>
     */
    Decision check(boolean admin);

    enum Outcome {
        ALLOW,
        BLOCKED,
        UNAVAILABLE
    }

    record Decision(Outcome outcome, String reason) {

        public Decision {
            Objects.requireNonNull(outcome, "outcome");
            if (outcome == Outcome.BLOCKED && (reason == null || reason.isBlank())) {
                throw new IllegalArgumentException("Blocked maintenance decision requires a non-blank reason");
            }
            if (outcome != Outcome.BLOCKED && reason != null) {
                throw new IllegalArgumentException("Only BLOCKED maintenance decision may carry a reason");
            }
        }

        public static Decision allow() {
            return new Decision(Outcome.ALLOW, null);
        }

        public static Decision blocked(String reason) {
            return new Decision(Outcome.BLOCKED, reason);
        }

        public static Decision unavailable() {
            return new Decision(Outcome.UNAVAILABLE, null);
        }
    }
}
