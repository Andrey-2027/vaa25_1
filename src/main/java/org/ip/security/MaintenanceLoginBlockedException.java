package org.ip.security;

import org.springframework.security.authentication.AccountStatusException;

/**
 * Thrown from {@code DaoAuthenticationProvider} post-authentication checks when
 * shared maintenance admission denies a non-administrator login or cannot verify
 * the policy row (fail-closed).
 *
 * <p>Extends {@link AccountStatusException} so Spring Security {@code ProviderManager}
 * terminates immediately without consulting any fallback provider or parent manager.</p>
 */
public final class MaintenanceLoginBlockedException extends AccountStatusException {

    public static final String UNAVAILABLE_MESSAGE =
            "Вход временно недоступен, обратитесь к администратору.";

    private final boolean policyUnavailable;
    private final String reason;

    private MaintenanceLoginBlockedException(boolean policyUnavailable, String reason, String message) {
        super(message);
        this.policyUnavailable = policyUnavailable;
        this.reason = reason;
    }

    public static MaintenanceLoginBlockedException blocked(String reason) {
        String safeReason = (reason == null || reason.isBlank()) ? "Технические работы" : reason.strip();
        return new MaintenanceLoginBlockedException(
                false, safeReason, "Вход временно закрыт на обслуживание: " + safeReason);
    }

    public static MaintenanceLoginBlockedException unavailable() {
        return new MaintenanceLoginBlockedException(true, null, UNAVAILABLE_MESSAGE);
    }

    public boolean isPolicyUnavailable() {
        return policyUnavailable;
    }

    public String reason() {
        return reason;
    }

    public String userMessage() {
        return getMessage();
    }
}
