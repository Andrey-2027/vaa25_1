package org.ip.security;

import java.util.Collection;
import java.util.Objects;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsChecker;

/**
 * Post-authentication check for {@code DaoAuthenticationProvider} (17-6A.3).
 *
 * <p>Runs strictly after password verification:
 * <ol>
 *   <li>Preserves the standard {@link UserDetails#isCredentialsNonExpired()} check.</li>
 *   <li>Skips policy SQL when maintenance admission is disabled or the user has confirmed {@code ROLE_ADMIN}.</li>
 *   <li>Fails closed when maintenance admission is enabled but the gate bean is absent.</li>
 *   <li>Reads {@code diag_maintenance} via {@link MaintenanceAdmissionGate} on every non-admin login.</li>
 * </ol></p>
 */
public final class MaintenancePostAuthenticationChecks implements UserDetailsChecker {

    private static final Logger LOG = LoggerFactory.getLogger("ipro.telemetry.maintenance");

    private final ObjectProvider<MaintenanceAdmissionGate> admissionGateProvider;
    private final boolean maintenanceEnabled;

    public MaintenancePostAuthenticationChecks(
            ObjectProvider<MaintenanceAdmissionGate> admissionGateProvider,
            boolean maintenanceEnabled) {
        this.admissionGateProvider = Objects.requireNonNull(admissionGateProvider, "admissionGateProvider");
        this.maintenanceEnabled = maintenanceEnabled;
    }

    @Override
    public void check(UserDetails toCheck) {
        if (!toCheck.isCredentialsNonExpired()) {
            throw new CredentialsExpiredException("User credentials have expired");
        }
        if (!maintenanceEnabled) {
            return;
        }
        if (hasAdminRole(toCheck)) {
            return;
        }
        MaintenanceAdmissionGate gate = admissionGateProvider.getIfAvailable();
        if (gate == null || !gate.enabled()) {
            LOG.error("Maintenance admission is enabled, but MaintenanceAdmissionGate bean is unavailable; "
                    + "rejecting non-admin login");
            throw MaintenanceLoginBlockedException.unavailable();
        }
        var decision = gate.check(false);
        switch (decision.outcome()) {
            case ALLOW -> { }
            case BLOCKED -> throw MaintenanceLoginBlockedException.blocked(decision.reason());
            case UNAVAILABLE -> throw MaintenanceLoginBlockedException.unavailable();
        }
    }

    private static boolean hasAdminRole(UserDetails user) {
        Collection<? extends GrantedAuthority> authorities = user.getAuthorities();
        if (authorities == null) {
            return false;
        }
        return authorities.stream()
                .anyMatch(authority -> authority != null && "ROLE_ADMIN".equals(authority.getAuthority()));
    }
}
