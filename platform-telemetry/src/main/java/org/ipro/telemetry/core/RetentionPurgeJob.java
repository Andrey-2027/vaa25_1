package org.ipro.telemetry.core;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

/** Checks two independent retention schedules against database time and leases. */
public class RetentionPurgeJob {

    static final String JOURNAL = "journal-retention";
    static final String TRACE = "trace-retention";
    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.retention");
    private static final String DEFAULT_CRON = "0 0 3 * * *";
    private static final int BATCH_SIZE = 500;
    private static final int MAX_BATCHES = 10_000;
    private static final int LEASE_SECONDS = 60;
    private static final int STATEMENT_SECONDS = 10;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final RetentionJobLease lease;
    private final CronExpression journalCron;
    private final ZoneId zone = ZoneId.systemDefault();
    private final int eventsDays;
    private final int securityDays;
    private final int statsDays;
    private final int fieldAuditDays;
    private final int traceHours;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean traceRunning = new AtomicBoolean();

    public record TracePurgeStatus(int retentionHours, Instant lastSuccessAt, int deletedInLastRun, String lastError) { }

    public RetentionPurgeJob(JdbcTemplate jdbc, int eventsDays, int securityDays, int statsDays, int fieldAuditDays) {
        this(jdbc, eventsDays, securityDays, statsDays, fieldAuditDays, 72);
    }

    public RetentionPurgeJob(JdbcTemplate jdbc, int eventsDays, int securityDays, int statsDays,
                             int fieldAuditDays, int traceHours) {
        this(jdbc, eventsDays, securityDays, statsDays, fieldAuditDays, traceHours,
                Operation.defaultOrigin().runId(), DEFAULT_CRON);
    }

    public RetentionPurgeJob(JdbcTemplate jdbc, int eventsDays, int securityDays, int statsDays,
                             int fieldAuditDays, int traceHours, String runId, String journalCron) {
        this(jdbc, eventsDays, securityDays, statsDays, fieldAuditDays, traceHours, runId, journalCron, LEASE_SECONDS);
    }

    public RetentionPurgeJob(JdbcTemplate jdbc, int eventsDays, int securityDays, int statsDays,
                             int fieldAuditDays, int traceHours, String runId, String journalCron, DbClock clock) {
        this(jdbc, eventsDays, securityDays, statsDays, fieldAuditDays, traceHours, runId, journalCron, LEASE_SECONDS, clock);
    }

    RetentionPurgeJob(JdbcTemplate jdbc, int eventsDays, int securityDays, int statsDays,
                      int fieldAuditDays, int traceHours, String runId, String journalCron, int leaseSeconds) {
        this(jdbc, eventsDays, securityDays, statsDays, fieldAuditDays, traceHours, runId, journalCron, leaseSeconds,
                new DbClock(jdbc));
    }

    private RetentionPurgeJob(JdbcTemplate jdbc, int eventsDays, int securityDays, int statsDays,
                              int fieldAuditDays, int traceHours, String runId, String journalCron, int leaseSeconds,
                              DbClock clock) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource()));
        this.jdbc.setQueryTimeout(STATEMENT_SECONDS);
        this.namedJdbc = new NamedParameterJdbcTemplate(this.jdbc);
        this.lease = new RetentionJobLease(this.jdbc, runId, leaseSeconds, clock);
        this.journalCron = "-".equals(journalCron) ? null : CronExpression.parse(journalCron);
        this.eventsDays = eventsDays;
        this.securityDays = securityDays;
        this.statsDays = statsDays;
        this.fieldAuditDays = fieldAuditDays;
        this.traceHours = traceHours;
    }

    /** Compatibility constructor; former file directory/expiry parameters have no effect. */
    @Deprecated
    public RetentionPurgeJob(JdbcTemplate jdbc, String ignoredTraceDir,
                             int eventsDays, int securityDays, int statsDays, int ignoredFileTraceHours,
                             int fieldAuditDays) {
        this(jdbc, eventsDays, securityDays, statsDays, fieldAuditDays);
    }

    /** Spring schedules the first check when the context has initialized, followed by periodic checks. */
    @Scheduled(fixedDelay = 60_000)
    public void checkDueJobs() {
        purgeTraces();
        purge();
    }

    public void purge() {
        if (journalCron == null) return;
        runJob(JOURNAL, running, this::nextJournalRun, (token, progress) -> {
            purgeDays(token, progress, "operation_log", "started_at", "event_type = 'SECURITY'", securityDays);
            purgeDays(token, progress, "operation_log", "started_at", "event_type NOT IN ('SECURITY', 'TRACE')", eventsDays);
            purgeDays(token, progress, "perf_stats", "window_start", "1=1", statsDays);
            purgeDays(token, progress, "entity_change_log", "changed_at", "1=1", fieldAuditDays);
            purgeRows(token, progress, "trace_settings", "trace_until", "1=1", progress.now);
        });
    }

    public TracePurgeStatus traceStatus() {
        if (traceHours <= 0) return new TracePurgeStatus(traceHours, null, 0, null);
        try {
            var status = lease.result(TRACE);
            return new TracePurgeStatus(traceHours, status.lastSuccessAt(), status.deleted(), status.error());
        } catch (RuntimeException e) {
            return new TracePurgeStatus(traceHours, null, 0, e.getClass().getSimpleName());
        }
    }

    public void purgeTraces() {
        if (traceHours <= 0) return;
        runJob(TRACE, traceRunning, now -> now.plus(1, ChronoUnit.HOURS), (token, progress) ->
                purgeRows(token, progress, "operation_log", "started_at", "event_type = 'TRACE'",
                        progress.now.minus(traceHours, ChronoUnit.HOURS)));
    }

    private Instant nextJournalRun(Instant now) {
        var next = journalCron.next(now.atZone(zone));
        return next == null ? now.plus(1, ChronoUnit.DAYS) : next.toInstant();
    }

    private void runJob(String job, AtomicBoolean localGuard, UnaryOperator<Instant> nextRun,
                        BiConsumer<RetentionJobLease.Token, Progress> work) {
        if (!localGuard.compareAndSet(false, true)) return;
        try {
            TelemetryGuard.insideLogging(() -> executeJob(job, nextRun, work));
        } finally {
            localGuard.set(false);
        }
    }

    private void executeJob(String job, UnaryOperator<Instant> nextRun, BiConsumer<RetentionJobLease.Token, Progress> work) {
        RetentionJobLease.Token token = null;
        Progress progress = null;
        try {
            token = lease.tryAcquire(job);
            if (token == null) return;
            progress = new Progress(lease.now());
            work.accept(token, progress);
            requireLease(lease.finish(token, nextRun.apply(lease.now()), progress.deleted, null));
            if (progress.deleted > 0) log.info("retention {}: removed {} rows", job, progress.deleted);
        } catch (LeaseLost lost) {
            log.warn("retention {} stopped after losing its lease", job);
        } catch (RuntimeException e) {
            int deleted = progress == null ? 0 : progress.deleted;
            log.error("retention {} failed after deleting {} rows", job, deleted, e);
            if (token != null) {
                try {
                    lease.finish(token, lease.now().plus(1, ChronoUnit.MINUTES), deleted, e.getClass().getSimpleName());
                } catch (RuntimeException publicationFailure) {
                    log.warn("could not publish failure for retention {}", job, publicationFailure);
                }
            }
        }
    }

    private void purgeDays(RetentionJobLease.Token token, Progress progress, String table, String timeColumn,
                           String filter, int days) {
        if (days > 0) purgeRows(token, progress, table, timeColumn, filter, progress.now.minus(days, ChronoUnit.DAYS));
    }

    private void purgeRows(RetentionJobLease.Token token, Progress progress, String table, String timeColumn,
                           String filter, Instant before) {
        Timestamp cutoff = Timestamp.from(before);
        var sql = lease.batch(table, timeColumn, filter);
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            requireLease(lease.renew(token));
            var ids = jdbc.queryForList(sql.select(), Long.class, cutoff, BATCH_SIZE);
            if (ids.isEmpty()) return;
            progress.deleted += namedJdbc.update(sql.delete(), Map.of("cutoff", cutoff, "ids", ids,
                    "job", token.job(), "owner", token.owner(), "epoch", token.epoch()));
            if (ids.size() < BATCH_SIZE) return;
        }
    }

    private static void requireLease(boolean owned) {
        if (!owned) throw new LeaseLost();
    }

    private static final class Progress {
        private final Instant now;
        private int deleted;

        private Progress(Instant now) {
            this.now = now;
        }
    }

    private static final class LeaseLost extends RuntimeException { }
}
