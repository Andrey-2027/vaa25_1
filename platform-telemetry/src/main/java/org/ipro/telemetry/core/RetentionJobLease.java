package org.ipro.telemetry.core;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.StatementCallback;

/** Conditional database updates protect both the lease and its published result. */
final class RetentionJobLease {
    private final JdbcTemplate jdbc;
    private final String owner;
    private final int seconds;
    private final Set<String> seeded = ConcurrentHashMap.newKeySet();
    private final DbClock clock;

    RetentionJobLease(JdbcTemplate jdbc, String owner, int seconds) {
        this(jdbc, owner, seconds, new DbClock(jdbc));
    }

    RetentionJobLease(JdbcTemplate jdbc, String owner, int seconds, DbClock clock) {
        this.jdbc = jdbc;
        this.clock = Objects.requireNonNull(clock);
        this.owner = Objects.requireNonNull(owner);
        if (owner.isBlank() || owner.length() > 64 || seconds < 1) throw new IllegalArgumentException("Invalid job lease settings");
        this.seconds = seconds;
    }

    Token tryAcquire(String job) {
        var sql = clock.dialect().requireRetention();
        ensureRow(job);
        String now = sql.now();
        int acquired = jdbc.update("""
                UPDATE diag_job_lease SET owner_run_id = ?, epoch = epoch + 1, lease_until = %s
                WHERE job_name = ? AND (next_run_at IS NULL OR next_run_at <= %s)
                  AND (owner_run_id IS NULL OR lease_until <= %s)
                """.formatted(sql.leaseUntil(), now, now), owner, seconds, job);
        if (acquired == 0) return null;
        return jdbc.query("SELECT epoch FROM diag_job_lease WHERE job_name = ? AND owner_run_id = ? AND lease_until > " + now,
                (rs, row) -> new Token(job, owner, rs.getLong(1)), job, owner).stream().findFirst().orElse(null);
    }

    boolean renew(Token token) {
        var sql = clock.dialect().requireRetention();
        return jdbc.update("UPDATE diag_job_lease SET lease_until = " + sql.leaseUntil()
                        + " WHERE " + owns(sql.now(), "?", "?", "?"),
                seconds, token.job(), token.owner(), token.epoch()) == 1;
    }

    boolean finish(Token token, Instant next, int deleted, String error) {
        String now = clock.dialect().requireRetention().now();
        String success = error == null ? now : "last_success_at";
        return jdbc.update("UPDATE diag_job_lease SET owner_run_id = NULL, lease_until = NULL, next_run_at = ?, "
                        + "last_success_at = " + success + ", last_deleted = ?, last_error = ? WHERE "
                        + owns(now, "?", "?", "?"),
                Timestamp.from(next), deleted, error, token.job(), token.owner(), token.epoch()) == 1;
    }

    TelemetrySqlDialect.RetentionBatch batch(String table, String timeColumn, String filter) {
        var sql = clock.dialect().requireRetention();
        String fence = "EXISTS (SELECT 1 FROM diag_job_lease WHERE " + owns(sql.now(), ":job", ":owner", ":epoch") + ")";
        return sql.batch(table, timeColumn, filter, fence);
    }

    Instant now() {
        var dialect = clock.dialect();
        dialect.requireRetention();
        return jdbc.execute((StatementCallback<Instant>) dialect.clock()::read);
    }

    Result result(String job) {
        return jdbc.query("SELECT last_success_at, last_deleted, last_error FROM diag_job_lease WHERE job_name = ?",
                (rs, row) -> {
                    Timestamp success = rs.getTimestamp(1);
                    return new Result(success == null ? null : success.toInstant(), rs.getInt(2), rs.getString(3));
                }, job).stream().findFirst().orElse(new Result(null, 0, null));
    }

    private void ensureRow(String job) {
        if (seeded.contains(job)) return;
        try {
            jdbc.update("INSERT INTO diag_job_lease (job_name, epoch, last_deleted) "
                    + "SELECT ?, 0, 0 WHERE NOT EXISTS (SELECT 1 FROM diag_job_lease WHERE job_name = ?)", job, job);
        } catch (DuplicateKeyException concurrentlySeeded) {
            // The primary key makes creating the initial row safe on a fresh Hibernate-managed schema.
        }
        seeded.add(job);
    }

    private String owns(String now, String job, String run, String epoch) {
        return "job_name = " + job + " AND owner_run_id = " + run + " AND epoch = " + epoch + " AND lease_until > " + now;
    }

    record Token(String job, String owner, long epoch) { }

    record Result(Instant lastSuccessAt, int deleted, String error) { }
}
