package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Final P32/P33/P51 regression on both real supported database paths. */
class RetentionLeaseRegressionIT {
    enum Database { H2, POSTGRESQL }

    @ParameterizedTest
    @EnumSource(Database.class)
    void expiredOwnerCannotDeleteRenewOrPublishAfterTakeover(Database database) throws Exception {
        boolean postgres = database == Database.POSTGRESQL;
        String url = postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_URL")
                : "jdbc:h2:mem:lease_final_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        if (postgres) assertThat(url).startsWith("jdbc:postgresql://");
        var source = new DriverManagerDataSource(url,
                postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_USER") : "sa",
                postgres ? System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD") : "");
        var root = new JdbcTemplate(source);
        String schema = "lease_final_" + UUID.randomUUID().toString().replace("-", "");
        root.execute("CREATE SCHEMA " + schema);
        source.setSchema(schema);
        try (var connection = source.getConnection()) {
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"))
                    .populate(connection);
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE purge_probe (id bigint PRIMARY KEY, started_at timestamp with time zone)");
            var old = new RetentionJobLease(jdbc, "old", 30);
            var next = new RetentionJobLease(jdbc, "next", 30);
            var first = old.tryAcquire("final-regression");
            assertThat(first).isNotNull();
            assertThat(next.tryAcquire(first.job())).isNull();
            var now = old.now();
            jdbc.update("INSERT INTO purge_probe VALUES (?,?)", 1, Timestamp.from(now.minus(2, ChronoUnit.DAYS)));
            jdbc.update("INSERT INTO purge_probe VALUES (?,?)", 2, Timestamp.from(now));
            jdbc.update("UPDATE diag_job_lease SET lease_until=? WHERE job_name=?",
                    Timestamp.from(now.minusSeconds(1)), first.job());
            var second = next.tryAcquire(first.job());
            assertThat(second).isNotNull();
            assertThat(second.epoch()).isGreaterThan(first.epoch());
            var sql = old.batch("purge_probe", "started_at", "1=1");
            var cutoff = Timestamp.from(now.minus(1, ChronoUnit.DAYS));
            List<Long> ids = jdbc.queryForList(sql.select(), Long.class, cutoff, 1);
            assertThat(ids).containsExactly(1L);
            var named = new NamedParameterJdbcTemplate(jdbc);
            assertThat(named.update(sql.delete(), Map.of("cutoff", cutoff, "ids", ids,
                    "job", first.job(), "owner", first.owner(), "epoch", first.epoch()))).isZero();
            assertThat(old.renew(first)).isFalse();
            assertThat(old.finish(first, now.plusSeconds(60), 99, "stale")).isFalse();
            assertThat(next.renew(second)).isTrue();
            assertThat(named.update(sql.delete(), Map.of("cutoff", cutoff, "ids", ids,
                    "job", second.job(), "owner", second.owner(), "epoch", second.epoch()))).isEqualTo(1);
            assertThat(next.finish(second, now.plusSeconds(60), 1, null)).isTrue();
            assertThat(old.finish(first, now, 99, "late")).isFalse();
            assertThat(next.result(first.job()).deleted()).isEqualTo(1);
            assertThat(next.result(first.job()).error()).isNull();
            assertThat(jdbc.queryForList("SELECT id FROM purge_probe", Long.class)).containsExactly(2L);
            assertThat(old.tryAcquire(first.job())).isNull();
        } finally {
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
