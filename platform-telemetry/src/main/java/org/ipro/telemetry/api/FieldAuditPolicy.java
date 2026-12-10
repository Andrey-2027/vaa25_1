package org.ipro.telemetry.api;

/** Read-only listener policy for a mapped root type. No queries or event-existence checks. */
@FunctionalInterface
public interface FieldAuditPolicy {
    boolean captures(Class<?> rootEntityType);
}
