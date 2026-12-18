package org.ip.views.admin;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Captured identity, never inferred from a login name or from a TRACE scope. */
record SessionTraceTarget(UUID sessionKey, UUID runId, String user, String computer, Instant loginAt) {
    SessionTraceTarget { Objects.requireNonNull(sessionKey); Objects.requireNonNull(runId); Objects.requireNonNull(user); }
    String label() {
        return "Сеанс · " + user + (computer == null || computer.isBlank() ? "" : " · " + computer)
                + (loginAt == null ? " · время входа неизвестно" : " · вход " + TelemetryUi.formatTime(loginAt) + " МСК");
    }
}
