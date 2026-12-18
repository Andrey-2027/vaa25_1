package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.TransactionDefinition;

/** The JDBC operations selected for one database product. */
record TelemetrySqlDialect(String product, String version, ClockSql clock, DiagnosticRegistry registry,
                           RetentionSql retention, RegistryTimeouts registryTimeouts) {

    private static final String POSTGRESQL_NOW = "clock_timestamp()";
    private static final String H2_NOW = "CURRENT_TIMESTAMP(6)";
    private static final DiagnosticRegistryJdbc POSTGRESQL_REGISTRY = new DiagnosticRegistryJdbc(
            "ON CONFLICT (run_id) DO NOTHING", "ON CONFLICT (session_key) DO NOTHING", true);
    private static final DiagnosticRegistryJdbc H2_REGISTRY = new DiagnosticRegistryJdbc("", "", false);
    private static final DiagnosticRegistryJdbc POSTGRESQL_TRACE_REGISTRY = new DiagnosticRegistryJdbc(
            "ON CONFLICT (run_id) DO NOTHING", "ON CONFLICT (session_key) DO NOTHING", true, true);
    private static final DiagnosticRegistryJdbc H2_TRACE_REGISTRY = new DiagnosticRegistryJdbc("", "", false, true);

    DiagnosticRegistry requireRegistry(boolean traceApplications) throws SQLException {
        if (!traceApplications) return requireRegistry();
        return switch (product) {
            case "PostgreSQL" -> POSTGRESQL_TRACE_REGISTRY;
            case "H2" -> H2_TRACE_REGISTRY;
            case null, default -> throw new SQLException("Unsupported database for TRACE applications: " + product + " " + version, "0A000");
        };
    }

    static TelemetrySqlDialect detect(Connection connection) throws SQLException {
        var metadata = connection.getMetaData();
        String product = metadata.getDatabaseProductName();
        String version = metadata.getDatabaseProductVersion();
        return switch (product) {
            case "PostgreSQL" -> new TelemetrySqlDialect(product, version,
                    new OffsetClockSql("SELECT " + POSTGRESQL_NOW, """
                    SELECT db_time, db_time + (? * INTERVAL '1 minute')
                    FROM (SELECT %s AS db_time) clock
                    """.formatted(POSTGRESQL_NOW), 1_000, false), POSTGRESQL_REGISTRY,
                    new FetchFirstRetentionSql(POSTGRESQL_NOW, POSTGRESQL_NOW + " + (? * INTERVAL '1 second')"),
                    TelemetrySqlDialect::configurePostgresRegistry);
            case "H2" -> new TelemetrySqlDialect(product, version, new OffsetClockSql("SELECT " + H2_NOW,
                    "SELECT " + H2_NOW + ", DATEADD(MINUTE, ?, " + H2_NOW + ")", 1_000, true), H2_REGISTRY,
                    new FetchFirstRetentionSql(H2_NOW, "DATEADD(SECOND, ?, " + H2_NOW + ")"),
                    TelemetrySqlDialect::configureH2Registry);
            case null, default -> new TelemetrySqlDialect(product, version, null, null, null, null);
        };
    }

    String unsupportedClockReason() {
        return "Unsupported database for telemetry clock: " + product + " " + version;
    }

    DiagnosticRegistry requireRegistry() throws SQLException {
        if (registry == null) {
            throw new SQLException("Unsupported database for telemetry registry: " + product + " " + version, "0A000");
        }
        return registry;
    }

    RetentionSql requireRetention() {
        if (retention == null) {
            throw new IllegalStateException("Unsupported database for telemetry retention: " + product + " " + version);
        }
        return retention;
    }

    FieldAuditSearchSql requireHistorySearch() {
        return switch(product) {
            case "PostgreSQL" -> FieldAuditSearchSql.postgresql();
            case "H2" -> FieldAuditSearchSql.h2();
            case null, default -> throw new IllegalStateException("Unsupported database for history search: " + product + " " + version);
        };
    }

    TraceWindowsJdbc requireTraceWindows() {
        return switch (product) {
            case "PostgreSQL", "H2" -> new TraceWindowsJdbc();
            case null, default -> throw new IllegalStateException("Unsupported database for addressed TRACE: " + product + " " + version);
        };
    }

    SessionCommandsJdbc requireSessionCommands() {
        return switch (product) {
            case "PostgreSQL" -> new SessionCommandsJdbc("SELECT db_time, db_time + (? * INTERVAL '1 second') FROM (SELECT clock_timestamp() AS db_time) command_clock", "s.user_id COLLATE \"C\" = ?");
            case "H2" -> new SessionCommandsJdbc("SELECT CURRENT_TIMESTAMP(6), DATEADD(SECOND, ?, CURRENT_TIMESTAMP(6))", "s.user_id = ?");
            case null, default -> throw new IllegalStateException("Unsupported database for session commands: " + product + " " + version);
        };
    }

    MaintenancePolicyJdbc requireMaintenancePolicy() {
        return switch (product) {
            case "PostgreSQL" -> new MaintenancePolicyJdbc(POSTGRESQL_NOW);
            case "H2" -> new MaintenancePolicyJdbc(H2_NOW);
            case null, default -> throw new IllegalStateException(
                    "Unsupported database for maintenance policy: " + product + " " + version);
        };
    }

    String traceEvidenceIdentity() {
        return switch (product) {
            case "PostgreSQL" -> "session_id COLLATE \"C\" = ? AND trace_window_id = ? AND event_type = 'TRACE'";
            case "H2" -> "session_id = ? AND trace_window_id = ? AND event_type = 'TRACE'";
            case null, default -> throw new IllegalStateException("Unsupported database for TRACE evidence: " + product + " " + version);
        };
    }

    HistoryReadPolicy requireHistoryReadPolicy() {
        return switch(product) {
            case "PostgreSQL" -> new HistoryReadPolicy.Isolation("PostgreSQL repeatable read",
                    TransactionDefinition.ISOLATION_REPEATABLE_READ);
            case "H2" -> new HistoryReadPolicy.Isolation("H2 serializable",
                    TransactionDefinition.ISOLATION_SERIALIZABLE);
            case null, default -> throw new IllegalStateException(
                    "Unsupported database for history read: " + product + " " + version);
        };
    }

    HistoryReadPolicy requireRegistryReadPolicy() {
        if (registry == null) {
            throw new IllegalStateException("Unsupported database for registry read: " + product + " " + version);
        }
        return requireHistoryReadPolicy();
    }

    interface RegistryTimeouts {
        TimeoutScope configure(Connection connection, int querySeconds, int lockMillis, int transactionSeconds)
                throws SQLException;
    }

    interface TimeoutScope extends AutoCloseable {
        @Override
        void close() throws SQLException;
    }

    private static TimeoutScope configurePostgresRegistry(Connection connection, int querySeconds, int lockMillis,
                                                          int transactionSeconds) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT set_config('statement_timeout', ?, true), set_config('lock_timeout', ?, true),
                       CASE WHEN current_setting('transaction_timeout', true) IS NOT NULL
                            THEN set_config('transaction_timeout', ?, true) END
                """)) {
            statement.setQueryTimeout(querySeconds);
            statement.setString(1, querySeconds + "s");
            statement.setString(2, lockMillis + "ms");
            statement.setString(3, transactionSeconds + "s");
            statement.execute();
        }
        return () -> { };
    }

    private static TimeoutScope configureH2Registry(Connection connection, int querySeconds, int lockMillis,
                                                    int transactionSeconds) throws SQLException {
        // JdbcTemplate's callback proxy applies the transaction timeout to every newly created statement.
        // H2 stores query timeout on the connection: capture/restore through the target to avoid saving
        // that temporary timeout as the original value or reapplying it while restoring LOCK_TIMEOUT.
        var target = DataSourceUtils.getTargetConnection(connection);
        int previousLock;
        int previousQuery;
        try (var statement = target.createStatement()) {
            previousQuery = statement.getQueryTimeout();
            try (var result = statement.executeQuery("SELECT LOCK_TIMEOUT()")) {
                result.next();
                previousLock = result.getInt(1);
            }
            statement.execute("SET LOCK_TIMEOUT " + lockMillis);
        }
        return () -> {
            try (var statement = target.createStatement()) {
                statement.setQueryTimeout(previousQuery);
                statement.execute("SET LOCK_TIMEOUT " + previousLock);
            }
        };
    }

    interface RetentionSql {
        String now();

        /** Binds the lease duration in seconds. */
        String leaseUntil();

        RetentionBatch batch(String table, String timeColumn, String filter, String fence);
    }

    record RetentionBatch(String select, String delete) { }

    private record FetchFirstRetentionSql(String now, String leaseUntil) implements RetentionSql {
        @Override
        public RetentionBatch batch(String table, String timeColumn, String filter, String fence) {
            String target = table + " WHERE " + filter + " AND " + timeColumn + " < ";
            String select = "SELECT id FROM " + target + "? ORDER BY " + timeColumn + ", id FETCH FIRST ? ROWS ONLY";
            String delete = "DELETE FROM " + target + ":cutoff AND id IN (:ids) AND " + fence;
            return new RetentionBatch(select, delete);
        }
    }

    interface ClockSql {
        Instant read(Statement statement) throws SQLException;

        WindowTimes readWindow(Statement statement, int minutes) throws SQLException;

        long precisionNanos();

        boolean requiresAutocommit();
    }

    record WindowTimes(Instant createdAt, Instant until) { }

    private record OffsetClockSql(String query, String windowQuery, long precisionNanos,
                                  boolean requiresAutocommit) implements ClockSql {
        @Override
        public Instant read(Statement statement) throws SQLException {
            try (var rows = statement.executeQuery(query)) {
                OffsetDateTime time = rows.next() ? rows.getObject(1, OffsetDateTime.class) : null;
                return time == null ? null : time.toInstant();
            }
        }

        @Override
        public WindowTimes readWindow(Statement statement, int minutes) throws SQLException {
            try (var query = statement.getConnection().prepareStatement(windowQuery)) {
                query.setQueryTimeout(statement.getQueryTimeout());
                query.setInt(1, minutes);
                try (var row = query.executeQuery()) {
                    if (!row.next()) {
                        return null;
                    }
                    return new WindowTimes(row.getObject(1, OffsetDateTime.class).toInstant(),
                            row.getObject(2, OffsetDateTime.class).toInstant());
                }
            }
        }
    }
}
