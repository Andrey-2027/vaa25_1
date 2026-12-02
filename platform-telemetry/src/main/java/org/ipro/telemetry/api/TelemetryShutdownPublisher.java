package org.ipro.telemetry.api;

/**
 * Optional Spring bean invoked once during context destruction, after the telemetry
 * drain step and before the publisher's dependencies are destroyed.
 * Supply the resources needed to publish when creating the bean. Publication runs
 * on a separate thread. When the wait expires, Spring requests interruption and
 * continues closing resources. Implementations must bound their I/O.
 */
@FunctionalInterface
public interface TelemetryShutdownPublisher {

    void publishOnShutdown();
}
