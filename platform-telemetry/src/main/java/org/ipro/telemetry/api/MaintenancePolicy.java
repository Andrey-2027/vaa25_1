package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.Objects;

/** Persistent admission policy shared by all JVMs using the same database.
 * Text budgets use UTF-16 code units, as in session termination commands, so every accepted
 * value fits both PostgreSQL and H2. This value does not authenticate a caller or confirm
 * that any JVM enforces the policy. */
public record MaintenancePolicy(Mode mode, long version, String changedBy, Instant changedAt, String reason) {
    public enum Mode { OPEN, LOGIN_BLOCKED }

    public MaintenancePolicy {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(changedAt, "changedAt");
        if (version < 1) throw new IllegalArgumentException("Policy version must be positive");
        requireText(changedBy, "changedBy", 64);
        requireText(reason, "reason", 500);
    }

    private static void requireText(String value, String name, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must contain 1.." + maximum + " characters");
        }
    }
}
