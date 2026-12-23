package org.ip.security;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Application-owned {@link MaintenanceGateSupport} implementation (17-6A.5).
 *
 * <p>Reports active support only when maintenance admission is enabled, a live
 * {@link MaintenanceAdmissionGate} bean is enabled, and both security filter chains
 * (Vaadin interactive login and stateless HTTP Basic) have been wired with the shared
 * maintenance-aware {@code DaoAuthenticationProvider}.</p>
 */
public final class MaintenanceGateRegistration implements MaintenanceGateSupport {

    private final ObjectProvider<MaintenanceAdmissionGate> admissionGateProvider;
    private final boolean maintenanceEnabled;
    private final AtomicBoolean vaadinChainWired = new AtomicBoolean();
    private final AtomicBoolean basicChainWired = new AtomicBoolean();

    public MaintenanceGateRegistration(
            ObjectProvider<MaintenanceAdmissionGate> admissionGateProvider,
            boolean maintenanceEnabled) {
        this.admissionGateProvider = Objects.requireNonNull(admissionGateProvider, "admissionGateProvider");
        this.maintenanceEnabled = maintenanceEnabled;
    }

    public void markVaadinChainWired() {
        vaadinChainWired.set(true);
    }

    public void markBasicChainWired() {
        basicChainWired.set(true);
    }

    public boolean isVaadinChainWired() {
        return vaadinChainWired.get();
    }

    public boolean isBasicChainWired() {
        return basicChainWired.get();
    }

    @Override
    public boolean isActive() {
        if (!maintenanceEnabled || !vaadinChainWired.get() || !basicChainWired.get()) {
            return false;
        }
        MaintenanceAdmissionGate gate = admissionGateProvider.getIfAvailable();
        return gate != null && gate.enabled();
    }
}
