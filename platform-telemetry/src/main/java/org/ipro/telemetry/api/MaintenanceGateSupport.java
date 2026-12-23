package org.ipro.telemetry.api;

/**
 * Application-supplied indicator confirming that shared maintenance login admission is
 * wired into every active authentication entry point (interactive UI and stateless API).
 *
 * <p>The registry publisher uses this SPI solely to advertise {@link #CAPABILITY} in
 * {@code diag_instance.capabilities}. It never queries {@code diag_maintenance} and never
 * treats this capability as confirmation of a specific policy version.</p>
 */
@FunctionalInterface
public interface MaintenanceGateSupport {

    String CAPABILITY = "MAINTENANCE_GATE";

    boolean isActive();
}
