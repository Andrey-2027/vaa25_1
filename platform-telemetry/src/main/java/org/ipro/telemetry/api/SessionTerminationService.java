package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Administrator requests for one exact interactive login. Request IDs are supplied before the first attempt. */
public interface SessionTerminationService {
    String RESULT_AUDIT_UNCONFIRMED = "SECURITY_AUDIT_UNCONFIRMED";
    boolean enabled();
    /** Retrying the same ID and request returns the saved command without extending its deadline. */
    Command request(UUID commandId, Target target, String reason);
    Optional<Command> find(UUID commandId);
    /** Read-only command and exact retained lifecycle evidence with database time; absence of a session does not prove closure. */
    Optional<Inspection> inspect(UUID commandId);
    record SessionStatus(String state, Instant changedAt, Instant publishedAt, String endReason, String operationDetails) { }
    record Inspection(Command command, SessionStatus session, Instant readAt) { }

    record Target(UUID runId, UUID sessionKey, String userId) {
        public Target {
            Objects.requireNonNull(runId); Objects.requireNonNull(sessionKey); Objects.requireNonNull(userId);
            if (userId.isBlank() || userId.codePointCount(0, userId.length()) > 64)
                throw new IllegalArgumentException("Invalid termination target user");
        }
    }
    enum State { PENDING, DONE, FAILED, EXPIRED, UNSUPPORTED }
    record Command(UUID commandId, int protocolVersion, Target target, String requestedBy,
                   UUID requestedBySessionKey, String reason, Instant createdAt, Instant expiresAt,
                   State state, Instant completedAt, Instant appliedAt, String resultCode, String resultMessage) { }

    final class PendingCommandException extends IllegalStateException {
        private final UUID commandId;
        public PendingCommandException(UUID commandId) {
            super("A termination request is already pending for this login: " + commandId); this.commandId = commandId;
        }
        public UUID commandId() { return commandId; }
    }
    final class RequestConflictException extends IllegalArgumentException {
        public RequestConflictException() { super("Command ID already belongs to a different request"); }
    }
    final class TargetUnavailableException extends IllegalArgumentException {
        private final String code;
        public TargetUnavailableException(String code) { super("Termination target is unavailable: " + code); this.code = code; }
        public String code() { return code; }
    }
    final class OutcomeUnknownException extends IllegalStateException {
        private final UUID commandId;
        public OutcomeUnknownException(UUID commandId, Throwable cause) {
            super("Termination request outcome is unconfirmed; query or retry the same command ID: " + commandId, cause);
            this.commandId = commandId;
        }
        public UUID commandId() { return commandId; }
    }

    final class AuditUnavailableException extends IllegalStateException {
        private final UUID commandId;
        public AuditUnavailableException(UUID commandId) {
            super("SECURITY audit was not confirmed for session termination command " + commandId);
            this.commandId = commandId;
        }
        public UUID commandId() { return commandId; }
    }
}
