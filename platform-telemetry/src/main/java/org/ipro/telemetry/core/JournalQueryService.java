package org.ipro.telemetry.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.RegistryHealth;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Read-only доступ к журналу телеметрии для UI (этап 9): события
 * operation_log с фильтрами, payload по id, агрегаты perf_stats,
 * состояние sink (self-observation). Пакет org.ipro.telemetry — UI
 * не ходит в БД напрямую, только через этот сервис.
 * <p>
 * Доступ — только ROLE_ADMIN: проверка на уровне сервиса (а не только
 * в UI-классе), т.к. payload_json содержит потенциально чувствительные
 * данные (в т.ч. снимки сущностей). Вызов из не-админского контекста
 * завершается AccessDeniedException.
 */
public final class JournalQueryService {

    static final String EVENT_COLUMNS =
            "id, event_type, level, started_at, duration_ms, trace_id, user_id, operation,"
                    + " entity, entity_id, sql_count, sql_total_ms, n1, error_message";

    private final JdbcTemplate jdbc;
    private final RetentionPurgeJob retention;
    private final Supplier<EventSink> eventSink;
    private final TelemetryRunIdentity identity;
    private final Supplier<RegistryHealth> registryHealth;

    public JournalQueryService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    public JournalQueryService(JdbcTemplate jdbc, RetentionPurgeJob retention) {
        this(jdbc, retention, TelemetryBridge::getSink, null);
    }

    public JournalQueryService(JdbcTemplate jdbc, RetentionPurgeJob retention, Supplier<EventSink> eventSink,
                               TelemetryRunIdentity identity) {
        this(jdbc, retention, eventSink, identity, () -> null);
    }

    public JournalQueryService(JdbcTemplate jdbc, RetentionPurgeJob retention, Supplier<EventSink> eventSink,
                               TelemetryRunIdentity identity, Supplier<RegistryHealth> registryHealth) {
        this.jdbc = jdbc;
        this.retention = retention;
        this.eventSink = eventSink;
        this.identity = identity;
        this.registryHealth = registryHealth;
    }

    /** Фильтр выборки событий журнала (все условия необязательны). */
    public record EventFilter(
            String eventType,
            String level,
            String userId,
            String operation,
            String entity,
            Instant from,
            Instant to,
            Long minDurationMs,
            boolean n1Only,
            String errorContains,
            String traceId,
            int limit) {

        /** Конструктор обратной совместимости (старые вызовы без новых полей). */
        public EventFilter(String eventType, String userId, String operation, String entity,
                           Instant from, Instant to, Long minDurationMs, boolean n1Only, int limit) {
            this(eventType, null, userId, operation, entity, from, to, minDurationMs,
                    n1Only, null, null, limit);
        }
    }

    /** Строка журнала (без payload — он тяжёлый, берётся по id). */
    public record EventRow(
            long id,
            String eventType,
            String level,
            Instant startedAt,
            Long durationMs,
            String traceId,
            String userId,
            String operation,
            String entity,
            String entityId,
            Integer sqlCount,
            Long sqlTotalMs,
            boolean n1,
            String errorMessage) {
    }

    /** Агрегат L0 из perf_stats. */
    public record AggRow(
            String statKey,
            Instant windowStart,
            long count,
            double totalMs,
            double avgMs,
            double minMs,
            double maxMs,
            double p95Ms,
            Integer metricsVersion,
            String scope,
            Long thresholdMs,
            Long slowCount,
            Long errorCount,
            Double ownTotalMs,
            Instant windowEnd,
            Boolean partialWindow,
            String instanceId,
            String runId,
            String build) {

        public AggRow(String statKey, Instant windowStart, long count, double totalMs, double avgMs,
                      double minMs, double maxMs, double p95Ms) {
            this(statKey, windowStart, count, totalMs, avgMs, minMs, maxMs, p95Ms,
                    null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    /** Состояние async-sink (самонаблюдение). */
    public record SinkHealth(
            boolean active,
            int queueSize,
            long writtenEvents,
            long writtenStats,
            long writtenFieldChanges,
            long dropped,
            long failedBatches,
            String lastError,
            Origin origin,
            boolean countersAvailable) {

        public SinkHealth(boolean active, int queueSize, long writtenEvents, long writtenStats,
                          long writtenFieldChanges, long dropped, long failedBatches, String lastError) {
            this(active, queueSize, writtenEvents, writtenStats, writtenFieldChanges, dropped, failedBatches,
                    lastError, null, active);
        }
    }

    public List<EventRow> queryEvents(EventFilter filter) {
        requireAdmin();
        StringBuilder sql = new StringBuilder("SELECT " + EVENT_COLUMNS
                + " FROM operation_log WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (filter.eventType() != null && !filter.eventType().isBlank()) {
            sql.append(" AND event_type = ?");
            params.add(filter.eventType());
        }
        if (filter.level() != null && !filter.level().isBlank()) {
            sql.append(" AND level = ?");
            params.add(filter.level());
        }
        if (filter.traceId() != null && !filter.traceId().isBlank()) {
            sql.append(" AND trace_id = ?");
            params.add(filter.traceId().trim());
        }
        if (filter.errorContains() != null && !filter.errorContains().isBlank()) {
            sql.append(" AND error_message ILIKE ?");
            params.add("%" + filter.errorContains().trim() + "%");
        }
        if (filter.userId() != null && !filter.userId().isBlank()) {
            sql.append(" AND user_id ILIKE ?");
            params.add("%" + filter.userId() + "%");
        }
        if (filter.operation() != null && !filter.operation().isBlank()) {
            sql.append(" AND operation ILIKE ?");
            params.add("%" + filter.operation() + "%");
        }
        if (filter.entity() != null && !filter.entity().isBlank()) {
            sql.append(" AND entity ILIKE ?");
            params.add("%" + filter.entity() + "%");
        }
        if (filter.from() != null) {
            sql.append(" AND started_at >= ?");
            params.add(java.sql.Timestamp.from(filter.from()));
        }
        if (filter.to() != null) {
            sql.append(" AND started_at < ?");
            params.add(java.sql.Timestamp.from(filter.to()));
        }
        if (filter.minDurationMs() != null) {
            sql.append(" AND duration_ms >= ?");
            params.add(filter.minDurationMs().doubleValue());
        }
        if (filter.n1Only()) {
            sql.append(" AND n1 = true");
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        params.add(filter.limit() <= 0 ? 500 : Math.min(filter.limit(), 2000));
        return jdbc.query(sql.toString(), (rs, rowNum) -> mapEvent(rs), params.toArray());
    }

    /** payload_json события (дерево фреймов / SQL) или null. */
    public String payloadById(long id) {
        requireAdmin();
        List<String> payloads = jdbc.query(
                "SELECT payload FROM operation_log WHERE id = ?",
                (rs, rowNum) -> rs.getString(1), id);
        return payloads.isEmpty() ? null : payloads.get(0);
    }

    /** Saved TRACE payload, or null when details are unavailable. */
    public String tracePayloadById(long id) {
        requireAdmin();
        List<String> payloads = jdbc.query(
                "SELECT payload FROM operation_log WHERE id = ? AND event_type = 'TRACE'",
                (rs, rowNum) -> rs.getString(1), id);
        String payload = payloads.isEmpty() ? null : payloads.getFirst();
        return payload == null || payload.isBlank() ? null : payload;
    }

    /** Reads the current row and checks access at download time. JSON preserves the on-disk payload format. */
    public String exportTrace(long id, boolean json) {
        String payload = tracePayloadById(id);
        if (payload == null) return null;
        var details = OperationDetailsReader.read(payload);
        if (json) {
            if (details.limitations().contains("INVALID_PAYLOAD")) {
                throw new IllegalArgumentException("Saved trace payload is invalid JSON");
            }
            return payload;
        }
        return TraceFileRenderer.renderSaved(details, OperationDetailsReader.readError(payload),
                OperationDetailsReader.readOccurrence(payload));
    }

    /** Агрегаты perf_stats по области, по total_ms DESC. `method` выбирает старые строки. */
    public List<AggRow> aggregates(String scope, Instant from, int limit) {
        requireAdmin();
        StringBuilder sql = new StringBuilder("""
                SELECT stat_key, window_start, count, total_ms, avg_ms, min_ms, max_ms, p95_ms,
                       metrics_version, metric_scope, threshold_ms, slow_count, error_count, own_total_ms,
                       window_end, partial_window, instance_id, run_id, build
                FROM perf_stats WHERE 1=1
                """);
        List<Object> params = new ArrayList<>();
        if (scope != null && !scope.isBlank()) {
            sql.append(" AND (metric_scope = ? OR (metric_scope IS NULL AND stat_key LIKE ?))");
            params.add(scope);
            params.add(scope + ":%");
        }
        if (from != null) {
            sql.append(" AND window_start >= ?");
            params.add(java.sql.Timestamp.from(from));
        }
        sql.append(" ORDER BY total_ms DESC LIMIT ?");
        params.add(limit <= 0 ? 300 : Math.min(limit, 2000));
        return jdbc.query(sql.toString(), (rs, rowNum) -> new AggRow(
                rs.getString("stat_key"),
                rs.getTimestamp("window_start") == null ? null : rs.getTimestamp("window_start").toInstant(),
                rs.getLong("count"),
                rs.getDouble("total_ms"),
                rs.getDouble("avg_ms"),
                rs.getDouble("min_ms"),
                rs.getDouble("max_ms"),
                rs.getDouble("p95_ms"),
                rs.getObject("metrics_version", Integer.class),
                rs.getString("metric_scope"),
                rs.getObject("threshold_ms", Long.class),
                rs.getObject("slow_count", Long.class),
                rs.getObject("error_count", Long.class),
                rs.getObject("own_total_ms", Double.class),
                rs.getTimestamp("window_end") == null ? null : rs.getTimestamp("window_end").toInstant(),
                rs.getObject("partial_window", Boolean.class),
                rs.getString("instance_id"),
                rs.getString("run_id"),
                rs.getString("build")), params.toArray());
    }

    /** Локальные счётчики writer и идентичность текущего запуска. */
    public SinkHealth sinkHealth() {
        requireAdmin();
        EventSink sink = eventSink.get();
        Origin origin = identity == null ? null : identity.origin();
        if (sink instanceof AsyncEventSink async) {
            AsyncEventSink.SinkState state = async.getState();
            return new SinkHealth(true, state.queueSize(), state.writtenEvents(),
                    state.writtenStats(), state.writtenFieldChanges(), state.dropped(),
                    state.failedBatches(), state.lastError(), origin, true);
        }
        return new SinkHealth(sink != null && !sink.isNoop(), 0, 0, 0, 0, 0, 0, null, origin, false);
    }

    public RegistryHealth registryHealth() {
        requireAdmin();
        RegistryHealth reading = registryHealth.get();
        return reading != null ? reading : new RegistryHealth(RegistryHealth.State.DISABLED, null, null, null);
    }

    public RetentionPurgeJob.TracePurgeStatus tracePurgeStatus() {
        requireAdmin();
        return retention == null ? null : retention.traceStatus();
    }

    private void requireAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean admin = auth != null && auth.isAuthenticated()
                && !(auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
                && !"anonymousUser".equals(auth.getPrincipal()) && auth.getAuthorities().stream()
                .anyMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()));
        if (!admin) {
            throw new AccessDeniedException("journal access requires ROLE_ADMIN");
        }
    }

    static EventRow mapEvent(ResultSet rs) throws SQLException {
        return new EventRow(
                rs.getLong("id"),
                rs.getString("event_type"),
                rs.getString("level"),
                rs.getTimestamp("started_at") == null ? null : rs.getTimestamp("started_at").toInstant(),
                rs.getObject("duration_ms") == null ? null : Math.round(rs.getDouble("duration_ms")),
                rs.getString("trace_id"),
                rs.getString("user_id"),
                rs.getString("operation"),
                rs.getString("entity"),
                rs.getString("entity_id"),
                rs.getObject("sql_count") == null ? null : rs.getInt("sql_count"),
                rs.getObject("sql_total_ms") == null ? null : Math.round(rs.getDouble("sql_total_ms")),
                rs.getBoolean("n1"),
                rs.getString("error_message"));
    }
}
