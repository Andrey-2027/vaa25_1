package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
class RetentionLeaseProcessesIT {
    @TempDir Path directory;

    @Test
    void p32ConcurrentStartsCatchUpBothJobsOnlyOnce() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.jdbc.update("UPDATE diag_job_lease SET next_run_at = now() - interval '12 hours', last_success_at = now() - interval '1 day'");
            fixture.jdbc.update("INSERT INTO operation_log VALUES (1, 'TRACE', now() - interval '80 hours'), "
                    + "(2, 'ACTION', now() - interval '100 days'), (3, 'TRACE', now())");
            fixture.start("first", false, true);
            fixture.start("second", false, true);
            await(() -> Files.exists(directory.resolve("first.ready")) && Files.exists(directory.resolve("second.ready")), "workers ready");
            Files.createFile(directory.resolve("start"));
            fixture.completed("first");
            fixture.completed("second");

            assertThat(fixture.jdbc.queryForList("SELECT id FROM operation_log", Long.class)).containsExactly(3L);
            assertThat(fixture.jdbc.queryForList("SELECT epoch FROM diag_job_lease", Long.class)).containsExactly(1L, 1L);
            assertThat(fixture.jdbc.queryForList("SELECT last_deleted FROM diag_job_lease", Integer.class)).containsExactly(1, 1);
            assertThat(fixture.jdbc.queryForObject("SELECT count(*) FROM diag_job_lease WHERE owner_run_id IS NULL "
                    + "AND next_run_at > clock_timestamp() AND last_success_at > clock_timestamp() - interval '1 minute'", Integer.class))
                    .isEqualTo(2);
        }
    }

    @Test
    void p33ExpiredWorkerStopsAfterTakeoverAndCannotPublishAnOldResult() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.jdbc.update("INSERT INTO operation_log SELECT n, 'TRACE', now() - interval '80 hours' FROM generate_series(1, 601) n");
            fixture.start("old", true, false);
            Files.createFile(directory.resolve("start"));
            await(() -> Files.exists(directory.resolve("old.paused")), "old worker paused before its second DELETE");
            assertThat(fixture.jdbc.queryForObject("SELECT count(*) FROM operation_log", Integer.class)).isEqualTo(101);
            await(() -> Boolean.TRUE.equals(fixture.jdbc.queryForObject("SELECT lease_until <= clock_timestamp() "
                    + "FROM diag_job_lease WHERE job_name = 'trace-retention'", Boolean.class)), "old lease actually expired");

            fixture.start("new", false, false);
            fixture.completed("new");
            var lease = new RetentionJobLease(fixture.jdbc, "old", 3);
            var result = lease.result(RetentionPurgeJob.TRACE);
            var old = new RetentionJobLease.Token(RetentionPurgeJob.TRACE, "old", 1);
            assertThat(result.deleted()).isEqualTo(101);
            assertThat(result.lastSuccessAt()).isNotNull();
            assertThat(lease.renew(old)).isFalse();
            assertThat(lease.finish(old, Instant.now().plus(1, ChronoUnit.HOURS), 500, null)).isFalse();
            fixture.jdbc.update("INSERT INTO operation_log VALUES (501, 'TRACE', now() - interval '80 hours'), "
                    + "(602, 'TRACE', now() - interval '80 hours')");
            Files.createFile(directory.resolve("old.release"));
            fixture.completed("old");

            assertThat(fixture.jdbc.queryForList("SELECT id FROM operation_log ORDER BY id", Long.class))
                    .containsExactly(501L, 602L);
            assertThat(lease.result(RetentionPurgeJob.TRACE)).isEqualTo(result);
            assertThat(fixture.jdbc.queryForObject("SELECT epoch FROM diag_job_lease WHERE job_name = 'trace-retention'", Long.class)).isEqualTo(2L);
            assertThat(Files.readString(directory.resolve("old.log"))).contains("stopped after losing its lease");
        }
    }

    private final class Fixture implements AutoCloseable {
        private final String schema = "trace_lease_" + UUID.randomUUID().toString().replace("-", "");
        private final String url;
        private final JdbcTemplate root;
        private final JdbcTemplate jdbc;
        private final List<Process> workers = new ArrayList<>();

        private Fixture() {
            String database = System.getenv("DIAGNOSTICS_TEST_DATABASE_URL");
            url = database + (database.contains("?") ? "&" : "?") + "currentSchema=" + schema;
            root = new JdbcTemplate(source(database));
            root.execute("CREATE SCHEMA " + schema);
            var source = source(url);
            var migration = new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"));
            migration.execute(source);
            migration.execute(source);
            jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE operation_log (id bigint PRIMARY KEY, event_type varchar(32), started_at timestamptz)");
            jdbc.execute("CREATE TABLE trace_settings (id bigint PRIMARY KEY, trace_until timestamptz)");
        }

        void start(String owner, boolean pause, boolean journal) throws Exception {
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")).replace('\\', '/');
            Path args = directory.resolve(owner + ".args");
            Files.writeString(args, "-Dfile.encoding=UTF-8\n-cp\n\"" + classpath + "\"\n" + Worker.class.getName()
                    + "\n" + owner + "\n" + pause + "\n" + journal + "\n");
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args);
            builder.environment().put("TRACE_LEASE_WORKER_URL", url);
            builder.environment().put("TRACE_LEASE_WORKER_DIR", directory.toString());
            builder.redirectErrorStream(true).redirectOutput(directory.resolve(owner + ".log").toFile());
            workers.add(builder.start());
        }

        void completed(String owner) throws Exception {
            await(() -> Files.exists(directory.resolve(owner + ".done")), "worker " + owner + " completed");
        }

        @Override public void close() throws Exception {
            for (var worker : workers) {
                if (!worker.waitFor(2, TimeUnit.SECONDS)) {
                    worker.destroyForcibly();
                    worker.waitFor(10, TimeUnit.SECONDS);
                }
            }
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static DriverManagerDataSource source(String url) {
        return new DriverManagerDataSource(url, System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private static void await(BooleanSupplier ready, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (!ready.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Timed out: " + description);
            Thread.sleep(30);
        }
    }

    public static final class Worker {
        @EnableScheduling
        static class Scheduling { }

        public static void main(String[] args) throws Exception {
            String owner = args[0];
            boolean pause = Boolean.parseBoolean(args[1]);
            boolean journal = Boolean.parseBoolean(args[2]);
            Path directory = Path.of(System.getenv("TRACE_LEASE_WORKER_DIR"));
            var datasource = source(System.getenv("TRACE_LEASE_WORKER_URL"));
            var input = pause ? new PausingSource(datasource, directory, owner) : datasource;
            var job = new RetentionPurgeJob(new JdbcTemplate(input), 90, 365, 0, 0, 72,
                    owner, journal ? "0 0 3 * * *" : "-", 3);
            Files.createFile(directory.resolve(owner + ".ready"));
            await(() -> Files.exists(directory.resolve("start")), "start barrier");
            var firstPass = new CountDownLatch(1);
            try (var context = new AnnotationConfigApplicationContext()) {
                context.register(Scheduling.class);
                context.registerBean(RetentionPurgeJob.class, () -> job);
                context.registerBean("taskScheduler", ThreadPoolTaskScheduler.class, () -> {
                    var scheduler = new ThreadPoolTaskScheduler();
                    scheduler.setTaskDecorator(task -> () -> {
                        try { task.run(); }
                        finally { firstPass.countDown(); }
                    });
                    return scheduler;
                });
                context.refresh();
                if (!firstPass.await(25, TimeUnit.SECONDS)) throw new AssertionError("First scheduled run did not complete");
            }
            Files.createFile(directory.resolve(owner + ".done"));
        }
    }

    private static final class PausingSource extends DelegatingDataSource {
        private final Path directory;
        private final String owner;
        private final AtomicInteger deletes = new AtomicInteger();

        private PausingSource(DriverManagerDataSource source, Path directory, String owner) {
            super(source);
            this.directory = directory;
            this.owner = owner;
        }

        @Override public Connection getConnection() throws SQLException {
            var connection = super.getConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        Object value = invoke(connection, method, args);
                        if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                                && sql.startsWith("DELETE FROM operation_log") && sql.contains("event_type = 'TRACE'")) {
                            return wrapDelete((PreparedStatement) value);
                        }
                        return value;
                    });
        }

        private PreparedStatement wrapDelete(PreparedStatement statement) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                        if (method.getName().equals("executeUpdate") && deletes.incrementAndGet() == 2) {
                            // The first batch is committed. The second has selected its IDs but holds no locks.
                            Files.createFile(directory.resolve(owner + ".paused"));
                            await(() -> Files.exists(directory.resolve(owner + ".release")), "paused worker release");
                        }
                        return invoke(statement, method, args);
                    });
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try { return method.invoke(target, args); }
            catch (InvocationTargetException e) { throw e.getCause(); }
        }
    }
}
