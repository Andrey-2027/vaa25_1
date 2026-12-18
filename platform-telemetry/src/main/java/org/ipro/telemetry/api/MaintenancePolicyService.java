package org.ipro.telemetry.api;

import java.util.UUID;

/** Administrator-only policy management. Does not install or advertise a login gate. */
public interface MaintenancePolicyService {
    boolean enabled();

    /** Fresh required row; authentication and ROLE_ADMIN are checked on every call. */
    MaintenancePolicy read();

    /** CAS and SECURITY audit commit together in an independent transaction. The actor is
     * captured from server authentication. No automatic replay after a commit failure. */
    MaintenancePolicy change(long expectedVersion, MaintenancePolicy.Mode mode, String reason);

    final class VersionConflictException extends RuntimeException {
        private final long expectedVersion;
        private final long actualVersion;
        public VersionConflictException(long expectedVersion, long actualVersion) {
            super("Maintenance policy version changed: expected " + expectedVersion + ", actual " + actualVersion);
            this.expectedVersion = expectedVersion;
            this.actualVersion = actualVersion;
        }
        public long expectedVersion() { return expectedVersion; }
        public long actualVersion() { return actualVersion; }
    }

    final class AuditUnavailableException extends RuntimeException {
        public AuditUnavailableException(Throwable cause) {
            super("Maintenance policy change requires transactional SECURITY audit", cause);
        }
    }

    /** The caller must refresh policy/investigate the request ID, never blindly retry with
     * the old version or assume that either OPEN or LOGIN_BLOCKED was restored. */
    final class OutcomeUnknownException extends RuntimeException {
        private final UUID requestId;
        public OutcomeUnknownException(UUID requestId, Throwable cause) {
            super("Maintenance policy commit is unconfirmed: " + requestId, cause);
            this.requestId = requestId;
        }
        public UUID requestId() { return requestId; }
    }
}
