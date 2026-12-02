package org.ipro.telemetry.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.ipro.telemetry.model.OperationLogEntity;
import org.ipro.telemetry.repository.OperationLogRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Поисковый слой журнала телеметрии для UI «Диагностика»: ленивая выборка
 * operation_log через {@link OperationLogRepository} (Specification +
 * Pageable) и группировка повторяющихся ошибок.
 * <p>
 * Доступ — только ROLE_ADMIN, проверка на уровне сервиса (тот же принцип,
 * что в {@link JournalQueryService}): payload_json содержит потенциально
 * чувствительные данные, одной проверки в UI недостаточно.
 */
public final class JournalSearchService {

    /** Максимальный размер страницы ленивого грида (защита от «всё сразу»). */
    public static final int MAX_PAGE_SIZE = 200;

    private final OperationLogRepository repository;
    private final JdbcTemplate jdbc;

    public JournalSearchService(OperationLogRepository repository, JdbcTemplate jdbc) {
        this.repository = repository;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------ поиск

    /** Ленивая страница журнала; сортировка и смещение приходят из грида. */
    public Page<OperationLogEntity> search(Specification<OperationLogEntity> spec, Pageable pageable) {
        requireAdmin();
        return repository.findAll(spec, pageable);
    }

    // ------------------------------------------------ Specification-хелперы

    public static Specification<OperationLogEntity> eventTypeEq(String eventType) {
        return (root, query, cb) -> eventType == null || eventType.isBlank()
                ? cb.conjunction()
                : cb.equal(root.get("eventType"), eventType);
    }

    public static Specification<OperationLogEntity> levelEq(String level) {
        return (root, query, cb) -> level == null || level.isBlank()
                ? cb.conjunction()
                : cb.equal(root.get("level"), level);
    }

    public static Specification<OperationLogEntity> traceIdEq(String traceId) {
        return (root, query, cb) -> traceId == null || traceId.isBlank()
                ? cb.conjunction()
                : cb.equal(root.get("traceId"), traceId.trim());
    }

    /** Подстрока текста ошибки (без учёта регистра). */
    public static Specification<OperationLogEntity> errorMessageContains(String text) {
        return (root, query, cb) -> text == null || text.isBlank()
                ? cb.conjunction()
                : cb.like(cb.lower(cb.substring(root.get("errorMessage"), 1, 300)),
                        "%" + text.toLowerCase() + "%");
    }

    public static Specification<OperationLogEntity> durationGte(Long minDurationMs) {
        return (root, query, cb) -> minDurationMs == null
                ? cb.conjunction()
                : cb.ge(root.get("durationMs"), minDurationMs.doubleValue());
    }

    /** Нижняя граница периода по started_at (включительно). */
    public static Specification<OperationLogEntity> startedAtGte(Instant from) {
        return (root, query, cb) -> from == null
                ? cb.conjunction()
                : cb.greaterThanOrEqualTo(root.get("startedAt"), from);
    }

    /** Верхняя граница периода по started_at (не включительно). */
    public static Specification<OperationLogEntity> startedAtLte(Instant to) {
        return (root, query, cb) -> to == null
                ? cb.conjunction()
                : cb.lessThan(root.get("startedAt"), to);
    }

    public static Specification<OperationLogEntity> n1True() {
        return (root, query, cb) -> cb.isTrue(root.get("n1"));
    }

    // --------------------------------------------------- группировка ошибок

    /** Отфильтрованная группа повторяющихся ошибок (см. {@link ErrorGroupRow}). */
    public record ErrorGroupFilter(
            String userId,
            String operation,
            Instant from,
            Instant to) {
    }

    /** Versioned cause group, or a group of historical journal records if the version is absent. */
    public record ErrorGroupRow(
            long count,
            long distinctUsers,
            Instant firstSeen,
            Instant lastSeen,
            String operation,
            String errorFingerprint,
            Integer fingerprintVersion,
            boolean limited,
            String summary) {
        public ErrorGroupRow(long count, long distinctUsers, Instant firstSeen, Instant lastSeen,
                             String operation, String errorFingerprint) {
            this(count, distinctUsers, firstSeen, lastSeen, operation, errorFingerprint, null, false, errorFingerprint);
        }
    }

    private static final String LEGACY_MESSAGE = "SPLIT_PART(COALESCE(error_message, ''), E'\\n', 1)";
    private static final String OCCURRENCE_TIME =
            "(CASE WHEN fingerprint_version IS NULL THEN started_at ELSE occurred_at END)";
    private static final String ERROR_SCOPE = """
            FROM operation_log
            WHERE ((fingerprint_version IS NOT NULL AND fingerprint IS NOT NULL AND occurrence_id IS NOT NULL
                    AND occurred_at IS NOT NULL)
                OR (fingerprint_version IS NULL AND event_type = 'ERROR' AND level = 'ERROR'))
            """;

    /** Groups versioned occurrences by cause and historical rows by their legacy grouping key. */
    public List<ErrorGroupRow> errorGroups(ErrorGroupFilter filter) {
        requireAdmin();
        requirePostgres();

        StringBuilder sql = new StringBuilder("""
                WITH evidence AS (
                    SELECT fingerprint_version, fingerprint_limited, operation, event_type, user_id,
                           %s AS observed_at,
                           %s AS summary,
                           CASE WHEN fingerprint_version IS NULL THEN operation END AS legacy_operation,
                           CASE WHEN fingerprint_version IS NULL THEN %s ELSE fingerprint END AS fingerprint,
                           CASE WHEN fingerprint_version IS NULL THEN CAST(id AS VARCHAR) ELSE occurrence_id END AS case_id
                """.formatted(OCCURRENCE_TIME, LEGACY_MESSAGE, LEGACY_MESSAGE));
        List<Object> params = new ArrayList<>();
        appendErrorScope(sql, params, filter);
        sql.append("""
                ), cases AS (
                    SELECT fingerprint_version, fingerprint, legacy_operation, case_id,
                           BOOL_OR(fingerprint_limited) AS limited,
                           COALESCE(MIN(user_id) FILTER (WHERE event_type IN ('ACTION', 'PERF_METHOD', 'TRACE')),
                                    MIN(user_id)) AS actor,
                           COALESCE(MIN(operation) FILTER (WHERE event_type IN ('ACTION', 'PERF_METHOD')),
                                    MIN(operation)) AS operation,
                           MIN(NULLIF(summary, '')) AS summary,
                           MIN(observed_at) AS observed_at
                    FROM evidence
                    GROUP BY fingerprint_version, fingerprint, legacy_operation, case_id
                )
                SELECT fingerprint_version, fingerprint, MIN(operation) AS operation, MIN(summary) AS summary,
                       BOOL_OR(limited) AS limited, COUNT(*) AS cnt, COUNT(DISTINCT actor) AS users,
                       MIN(observed_at) AS first_seen, MAX(observed_at) AS last_seen
                FROM cases
                GROUP BY fingerprint_version, fingerprint, legacy_operation
                ORDER BY cnt DESC, last_seen DESC, fingerprint_version NULLS LAST, fingerprint
                LIMIT 500
                """);
        return jdbc.query(sql.toString(), this::mapErrorGroup, params.toArray());
    }

    /** Returns the technical journal rows represented by the selected occurrence group. */
    public List<JournalQueryService.EventRow> errorGroupEvents(ErrorGroupFilter filter, ErrorGroupRow group) {
        requireAdmin();
        requirePostgres();
        StringBuilder sql = new StringBuilder("SELECT " + JournalQueryService.EVENT_COLUMNS + "\n");
        List<Object> params = new ArrayList<>();
        appendErrorScope(sql, params, filter);
        if (group.fingerprintVersion() == null) {
            sql.append(" AND fingerprint_version IS NULL AND operation IS NOT DISTINCT FROM ? AND ")
                    .append(LEGACY_MESSAGE).append(" = ?");
            params.add(group.operation());
        } else {
            sql.append(" AND fingerprint_version = ? AND fingerprint = ?");
            params.add(group.fingerprintVersion());
        }
        params.add(group.errorFingerprint());
        sql.append(" ORDER BY ").append(OCCURRENCE_TIME).append(" DESC, id DESC LIMIT 1000");
        return jdbc.query(sql.toString(), (rs, rowNum) -> JournalQueryService.mapEvent(rs), params.toArray());
    }

    private static void appendErrorScope(StringBuilder sql, List<Object> params, ErrorGroupFilter filter) {
        sql.append(ERROR_SCOPE);
        if (filter.userId() != null && !filter.userId().isBlank()) {
            sql.append(" AND user_id ILIKE ?");
            params.add("%" + filter.userId().trim() + "%");
        }
        if (filter.operation() != null && !filter.operation().isBlank()) {
            sql.append(" AND operation ILIKE ?");
            params.add("%" + filter.operation().trim() + "%");
        }
        if (filter.from() != null) {
            sql.append(" AND ").append(OCCURRENCE_TIME).append(" >= ?");
            params.add(java.sql.Timestamp.from(filter.from()));
        }
        if (filter.to() != null) {
            sql.append(" AND ").append(OCCURRENCE_TIME).append(" < ?");
            params.add(java.sql.Timestamp.from(filter.to()));
        }
    }

    private void requirePostgres() {
        Boolean postgres = jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName()));
        if (!Boolean.TRUE.equals(postgres)) {
            throw new IllegalStateException("Группировка ошибок поддерживает только PostgreSQL");
        }
    }

    private ErrorGroupRow mapErrorGroup(ResultSet rs, int rowNum) throws SQLException {
        String operation = rs.getString("operation");
        String fingerprint = rs.getString("fingerprint");
        String summary = rs.getString("summary");
        Integer version = rs.getObject("fingerprint_version", Integer.class);
        return new ErrorGroupRow(
                rs.getLong("cnt"),
                rs.getLong("users"),
                toInstant(rs.getTimestamp("first_seen")),
                toInstant(rs.getTimestamp("last_seen")),
                operation,
                fingerprint != null ? fingerprint : "",
                version, rs.getBoolean("limited"), summary == null && version == null ? fingerprint : summary);
    }

    private static Instant toInstant(java.sql.Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    // ---------------------------------------------------------------- права

    private void requireAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean admin = auth != null && auth.getAuthorities().stream()
                .anyMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()));
        if (!admin) {
            throw new AccessDeniedException("journal access requires ROLE_ADMIN");
        }
    }
}
