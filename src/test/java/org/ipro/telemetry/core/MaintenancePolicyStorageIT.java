package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLNonTransientException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/** Execute both delivered DDLs and the same JDBC contract. PostgreSQL explicitly requires
 * DIAGNOSTICS_TEST_DATABASE_URL/USER/PASSWORD; a missing stand is not a successful skip. */
class MaintenancePolicyStorageIT {
    enum Database { H2, POSTGRESQL }

    @ParameterizedTest @EnumSource(Database.class)
    void migrationReplayPreservesBlockedPolicyAndSurvivesReconnection(Database database) throws Exception {
        try (var db = new Fixture(database, true)) {
            var initial = db.store.readRequired(db.connection, 2);
            assertThat(initial.mode()).isEqualTo(Mode.OPEN);
            assertThat(initial.version()).isEqualTo(1);
            assertThat(initial.changedBy()).isEqualTo("SYSTEM:MIGRATION");
            assertThat(initial.changedAt()).isNotNull();
            db.migrate(); db.migrate();
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(initial);
            var blocked = change(db, 1, Mode.LOGIN_BLOCKED, "Администратор 🧪", "Обновление схемы 🛠");
            var completeRow = db.jdbc.queryForMap("SELECT * FROM diag_maintenance");
            db.migrate(); db.migrate();
            assertThat(db.jdbc.queryForMap("SELECT * FROM diag_maintenance")).isEqualTo(completeRow);
            try (var restarted = db.connect()) {
                var newlySelected = TelemetrySqlDialect.detect(restarted).requireMaintenancePolicy();
                assertThat(newlySelected.readRequired(restarted, 2)).isEqualTo(blocked);
            }
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_maintenance", Integer.class)).isEqualTo(1);
            // Policy storage is independent of the presence registry and adds no policy confirmation columns.
            assertThat(db.jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema=?",
                    String.class, db.schema)).containsExactly("diag_maintenance");
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void databaseTimeVersionAndTransactionOwnership(Database database) throws Exception {
        try (var db = new Fixture(database, true)) {
            assertThatThrownBy(() -> db.store.compareAndSet(db.connection, 2, 1, Mode.LOGIN_BLOCKED, "admin", "work"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("caller-owned transaction");
            // Each database uses timestamp with time zone. Reading through JDBC returns the same instant.
            db.jdbc.update("UPDATE diag_maintenance SET changed_at=?",
                    OffsetDateTime.parse("2026-12-18T19:23:45.123456+09:00"));
            assertThat(db.store.readRequired(db.connection, 2).changedAt())
                    .isEqualTo(OffsetDateTime.parse("2026-12-18T10:23:45.123456Z").toInstant());
            var before = db.store.readRequired(db.connection, 2);
            db.connection.setAutoCommit(false);
            try {
                var lower = databaseNow(db.connection);
                var tentative = db.store.compareAndSet(db.connection, 2, before.version(), Mode.LOGIN_BLOCKED,
                        "админ", "Технические работы").orElseThrow();
                var upper = databaseNow(db.connection);
                assertThat(tentative.version()).isEqualTo(2);
                assertThat(tentative.changedAt()).isBetween(lower.toInstant(), upper.toInstant());
                // The storage must not commit on behalf of the future administrator/audit service.
                try (var observer = db.connect()) {
                    assertThat(db.store.readRequired(observer, 2)).isEqualTo(before);
                }
                db.connection.rollback();
            } finally { db.connection.setAutoCommit(true); }
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(before);
            var blocked = change(db, 1, Mode.LOGIN_BLOCKED, "админ", "Технические работы");
            var opened = change(db, blocked.version(), Mode.OPEN, "другой админ", "Работы завершены");
            assertThat(opened.version()).isEqualTo(3);
            assertThat(opened.changedBy()).isEqualTo("другой админ");
            assertThat(opened.reason()).isEqualTo("Работы завершены");
            db.connection.setAutoCommit(false);
            try {
                assertThat(db.store.compareAndSet(db.connection, 2, blocked.version(), Mode.LOGIN_BLOCKED,
                        "old admin", "stale card")).isEmpty();
                db.connection.commit();
            } finally { db.connection.setAutoCommit(true); }
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(opened);
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void singletonAndMetadataConstraints(Database database) throws Exception {
        try (var db = new Fixture(database, true)) {
            var before = db.store.readRequired(db.connection, 2);
            for (String invalid : List.of("policy_id=2", "policy_id=NULL", "mode='UNKNOWN'", "mode=NULL",
                    "version=0", "version=-1", "version=NULL", "changed_at=NULL", "changed_by=NULL",
                    "changed_by=''", "changed_by='   '", "reason=NULL", "reason=''", "reason='   '")) {
                assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_maintenance SET " + invalid))
                        .as(invalid).isInstanceOf(RuntimeException.class);
                assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(before);
            }
            assertThatThrownBy(() -> db.jdbc.update("INSERT INTO diag_maintenance SELECT * FROM diag_maintenance"))
                    .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_maintenance SET changed_by=?", "Ж".repeat(65)))
                    .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> db.jdbc.update("UPDATE diag_maintenance SET reason=?", "Я".repeat(501)))
                    .isInstanceOf(RuntimeException.class);
            var cyrillic = change(db, 1, Mode.LOGIN_BLOCKED, "Ж".repeat(64), "Я".repeat(500));
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(cyrillic);
            // The common Java budget fits H2's UTF-16 VARCHAR limit as well as PostgreSQL.
            var unicode = change(db, 2, Mode.LOGIN_BLOCKED, "🧪".repeat(32), "🛠".repeat(250));
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(unicode);
            assertThatThrownBy(() -> change(db, 3, Mode.OPEN, "🧪".repeat(33), "work"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> change(db, 3, Mode.OPEN, "admin", "🛠".repeat(251)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(unicode);
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void missingTableOrRequiredRowNeverCreatesOpen(Database database) throws Exception {
        try (var db = new Fixture(database, false)) {
            assertThatThrownBy(() -> db.store.readRequired(db.connection, 2)).isInstanceOf(SQLException.class);
            db.migrate();
            change(db, 1, Mode.LOGIN_BLOCKED, "admin", "work");
            db.jdbc.update("DELETE FROM diag_maintenance");
            assertThatThrownBy(() -> db.store.readRequired(db.connection, 2))
                    .isInstanceOf(SQLNonTransientException.class).hasMessageContaining("row is missing");
            db.connection.setAutoCommit(false);
            try {
                assertThatThrownBy(() -> db.store.compareAndSet(db.connection, 2, 2, Mode.OPEN, "admin", "work done"))
                        .isInstanceOf(SQLNonTransientException.class).hasMessageContaining("row is missing");
                db.connection.rollback();
            } finally { db.connection.setAutoCommit(true); }
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM diag_maintenance", Integer.class)).isZero();
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void malformedRequiredRowNeverBecomesAnAdmissionPolicy(Database database) throws Exception {
        try (var db = new Fixture(database, false)) {
            // Simulate an incomplete/foreign schema without relying on migration constraints.
            db.jdbc.execute("CREATE TABLE diag_maintenance(policy_id smallint,mode varchar(32),version bigint,"
                    + "changed_by varchar(64),changed_at timestamp with time zone,reason varchar(500))");
            db.jdbc.update("INSERT INTO diag_maintenance VALUES (1,'OPEN',1,'admin',CURRENT_TIMESTAMP,'work')");
            for (String malformed : List.of("mode='UNKNOWN'", "mode=NULL", "version=NULL", "version=0",
                    "changed_by=NULL", "changed_by=' '", "changed_at=NULL", "reason=NULL", "reason=' '")) {
                db.jdbc.update("UPDATE diag_maintenance SET " + malformed);
                assertThatThrownBy(() -> db.store.readRequired(db.connection, 2))
                        .as(malformed).isInstanceOf(SQLNonTransientException.class)
                        .hasMessage("Invalid maintenance policy row");
                db.jdbc.update("UPDATE diag_maintenance SET mode='OPEN',version=1,changed_by='admin',"
                        + "changed_at=CURRENT_TIMESTAMP,reason='work'");
            }
            db.jdbc.update("INSERT INTO diag_maintenance SELECT * FROM diag_maintenance");
            assertThatThrownBy(() -> db.store.readRequired(db.connection, 2))
                    .isInstanceOf(SQLNonTransientException.class).hasMessage("Duplicate maintenance policy rows");
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void ordinaryReadDoesNotHoldWriterAndNextReadSeesCommit(Database database) throws Exception {
        try (var db = new Fixture(database, true); var reader = db.connect();
             var workers = Executors.newSingleThreadExecutor()) {
            reader.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            reader.setAutoCommit(false);
            var alreadyRead = db.store.readRequired(reader, 2);
            assertThat(alreadyRead.mode()).isEqualTo(Mode.OPEN);
            var blocked = workers.submit(() -> change(db, 1, Mode.LOGIN_BLOCKED, "admin", "work"))
                    .get(5, TimeUnit.SECONDS);
            // No lock spans the local admission interval. A later RC read observes committed BLOCKED.
            assertThat(alreadyRead.mode()).isEqualTo(Mode.OPEN);
            assertThat(db.store.readRequired(reader, 2)).isEqualTo(blocked);
            reader.rollback();
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void concurrentWritersCannotOverwriteTheSameVersion(Database database) throws Exception {
        try (var db = new Fixture(database, true); var workers = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var results = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (String actor : List.of("admin-one", "admin-two")) {
                results.add(workers.submit(() -> {
                    try (var connection = db.connect()) {
                        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                        connection.setAutoCommit(false);
                        assertThat(db.store.readRequired(connection, 2).version()).isEqualTo(1);
                        ready.countDown();
                        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                        var result = db.store.compareAndSet(connection, 2, 1, Mode.LOGIN_BLOCKED, actor, actor);
                        connection.commit();
                        return result.isPresent();
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(results.get(0).get(5, TimeUnit.SECONDS), results.get(1).get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            var winner = db.store.readRequired(db.connection, 2);
            assertThat(winner.version()).isEqualTo(2);
            assertThat(winner.mode()).isEqualTo(Mode.LOGIN_BLOCKED);
            assertThat(winner.changedBy()).isIn("admin-one", "admin-two");
            assertThat(winner.reason()).isEqualTo(winner.changedBy());
        }
    }

    @ParameterizedTest @EnumSource(Database.class)
    void versionOverflowFailsWithoutChangingPolicy(Database database) throws Exception {
        try (var db = new Fixture(database, true)) {
            db.jdbc.update("UPDATE diag_maintenance SET version=?", Long.MAX_VALUE);
            var before = db.store.readRequired(db.connection, 2);
            assertThatThrownBy(() -> change(db, Long.MAX_VALUE, Mode.LOGIN_BLOCKED, "admin", "work"))
                    .isInstanceOf(SQLException.class);
            assertThat(db.store.readRequired(db.connection, 2)).isEqualTo(before);
        }
    }

    private static MaintenancePolicy change(Fixture db, long expected, Mode mode, String actor, String reason)
            throws Exception {
        try (var connection = db.connect()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
                var policy = db.store.compareAndSet(connection, 2, expected, mode, actor, reason).orElseThrow();
                connection.commit();
                return policy;
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private static OffsetDateTime databaseNow(Connection connection) throws SQLException {
        var dialect = TelemetrySqlDialect.detect(connection);
        try (var statement = connection.createStatement()) {
            return dialect.clock().read(statement).atOffset(ZoneOffset.UTC);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Database database;
        final String schema = "maintenance_" + UUID.randomUUID().toString().replace("-", "");
        final DriverManagerDataSource source;
        final Connection connection;
        final JdbcTemplate jdbc;
        final MaintenancePolicyJdbc store;

        Fixture(Database database, boolean migrate) throws Exception {
            this.database = database;
            if (database == Database.H2) {
                source = new DriverManagerDataSource("jdbc:h2:mem:" + schema + ";DATABASE_TO_LOWER=TRUE", "sa", "");
            } else {
                String url = System.getenv("DIAGNOSTICS_TEST_DATABASE_URL");
                assertThat(url).as("An isolated real PostgreSQL database is required").startsWith("jdbc:postgresql://");
                source = new DriverManagerDataSource(url, System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                        System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
            }
            connection = source.getConnection();
            try (var statement = connection.createStatement()) { statement.execute("CREATE SCHEMA " + schema); }
            connection.setSchema(schema);
            jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            store = TelemetrySqlDialect.detect(connection).requireMaintenancePolicy();
            if (migrate) migrate();
        }

        Connection connect() throws SQLException {
            var connection = source.getConnection();
            connection.setSchema(schema);
            return connection;
        }

        void migrate() {
            assertThatCode(() -> ScriptUtils.executeSqlScript(connection,
                    new FileSystemResource("scripts/telemetry-maintenance-"
                            + (database == Database.H2 ? "h2" : "postgresql") + ".sql"))).doesNotThrowAnyException();
        }

        @Override public void close() throws Exception {
            try {
                if (!connection.getAutoCommit()) connection.rollback();
                connection.setAutoCommit(true);
                connection.setSchema("public");
                try (var statement = connection.createStatement()) { statement.execute("DROP SCHEMA " + schema + " CASCADE"); }
            } finally { connection.close(); }
        }
    }
}
