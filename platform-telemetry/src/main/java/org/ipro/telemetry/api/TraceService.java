package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Управление L2-трассировкой по требованию (этап 7). Окна трассировки
 * хранятся в trace_settings (переживают рестарт) и кэшируются в памяти.
 * Пока окно активно — операции пользователя (или всех, userId "*")
 * собирают детальную трассу: полное дерево фреймов с текстами SQL
 * (без параметров — Hibernate 7 не отдаёт bind-значения без внешней
 * библиотеки), пишется trace-файл и событие EventType.TRACE.
 */
public interface TraceService {

    /** Идентификатор окна «для всех пользователей». */
    String ALL_USERS = "*";

    /** Доступность открытия нового окна TRACE в текущем экземпляре. */
    default StartAvailability startAvailability() {
        return StartAvailability.AVAILABLE;
    }

    /**
     * Включить трассировку для пользователя на N минут.
     *
     * @param userId  имя пользователя (не "*" и не null)
     * @param minutes длительность окна от 1 до 60 минут
     * @throws StartUnavailableException если запись трасс недоступна
     * @throws org.springframework.security.access.AccessDeniedException если нет аутентификации
     *         или для чужого/общего окна нет ROLE_ADMIN
     */
    void startTrace(String userId, int minutes);

    /** Включить трассировку для всех пользователей на N минут. См. {@link #startTrace}. */
    void startTraceForAll(int minutes);

    /** Выключить трассировку для пользователя (и «всех», если был задан "*"). */
    void stopTrace(String userId);

    /** Выключить все активные окна. */
    void stopAllTraces();

    /** true — для данного пользователя активно окно трассировки (или глобальное). */
    boolean isTraceActive(String userId);

    /** Активные окна (истёкшие исключаются). */
    List<TraceWindow> activeTraces();

    /** Schema/protocol opt-in; false retains the legacy USER/ALL API and SQL. */
    default boolean addressedTracingEnabled() { return false; }
    /** Administrator snapshot of currently requested windows; never used on the operation hot path. */
    default List<Window> requestedWindows() { return List.of(); }

    /** Create only if the scope has no row. Administrative API; conflicts never overwrite a newer window. */
    default Window startWindow(Scope scope, int minutes) { throw new UnsupportedOperationException("Addressed TRACE is disabled"); }

    /** Replace the exact observed generation, including a change of deadline. */
    default Window replaceWindow(Scope scope, UUID expectedWindowId, int minutes) { throw new UnsupportedOperationException("Addressed TRACE is disabled"); }

    /** Stop only the exact observed generation. Other applicable scopes remain in force. */
    default void stopWindow(Scope scope, UUID expectedWindowId) { throw new UnsupportedOperationException("Addressed TRACE is disabled"); }

    /** Audited administrative command. Null minutes means stop; null expected ID means create.
     * A false auditConfirmed result means the window changed but its request/result audit is incomplete.
     * Start/replace require a confirmed request audit. Stop remains possible with an explicit incomplete-audit result.
     * Never retry that command automatically. */
    default WindowChange changeWindow(Scope scope, UUID expectedWindowId, Integer minutes, String reason) {
        throw new UnsupportedOperationException("Audited TRACE control is disabled");
    }

    record WindowChange(UUID requestId, Window window, boolean auditConfirmed) { }

    final class AuditUnavailableException extends IllegalStateException {
        public AuditUnavailableException() { super("TRACE request audit was not confirmed; no window change attempted"); }
    }

    /** Process-local cache only. One immutable effective window, selected when a root starts. */
    default Window effectiveWindow(String userId, UUID runId, UUID sessionKey) { return null; }

    enum ScopeType { SESSION, USER, ALL }

    record Scope(ScopeType type, String userId, UUID runId, UUID sessionKey) {
        public Scope {
            Objects.requireNonNull(type, "type");
            if (userId == null || userId.isBlank() || userId.codePointCount(0, userId.length()) > 64)
                throw new IllegalArgumentException("TRACE requires an exact user ID of 1..64 characters");
            if (type == ScopeType.ALL ? !ALL_USERS.equals(userId) : ALL_USERS.equals(userId))
                throw new IllegalArgumentException("Invalid TRACE scope user");
            if (type == ScopeType.SESSION ? runId == null || sessionKey == null : runId != null || sessionKey != null)
                throw new IllegalArgumentException("SESSION requires runId/sessionKey; other scopes have no address");
        }
        public static Scope all() { return new Scope(ScopeType.ALL, ALL_USERS, null, null); }
        public static Scope user(String user) { return new Scope(ScopeType.USER, user, null, null); }
        public static Scope session(UUID run, UUID session, String user) { return new Scope(ScopeType.SESSION, user, run, session); }
        public String key() { return switch (type) {
            case ALL -> "ALL"; case USER -> "USER:" + userId; case SESSION -> "SESSION:" + sessionKey;
        }; }
    }

    record Window(Scope scope, UUID windowId, Instant traceUntil, Instant createdAt, String createdBy) {
        public Window {
            Objects.requireNonNull(scope); Objects.requireNonNull(windowId); Objects.requireNonNull(traceUntil);
        }
    }

    final class WindowConflictException extends IllegalStateException {
        public WindowConflictException() { super("TRACE window changed or no longer exists; refresh before retrying"); }
    }

    enum StartAvailability {
        AVAILABLE,
        DATABASE_JOURNAL_DISABLED,
        EVENT_SINK_UNAVAILABLE,
        DATABASE_TIME_UNAVAILABLE
    }

    final class StartUnavailableException extends IllegalStateException {
        private final StartAvailability availability;

        public StartUnavailableException(StartAvailability availability, String message) {
            super(message);
            this.availability = availability;
        }

        public StartAvailability availability() {
            return availability;
        }
    }

    record TraceWindow(String userId, Instant traceUntil) {
    }
}
