package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;

import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.model.OperationLogEntity;
import org.ipro.telemetry.model.PerfStatsEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;

class TelemetryConfirmedShutdownIT {
    @Test
    void h2CommitsTheTakenBatchTheFullQueueAndOneFinalWindow() throws Exception {
        try (var db = openH2()) {
            verifyDrain(db);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlCommitsTheTakenBatchTheFullQueueAndOneFinalWindow() throws Exception {
        try (var db = new Database(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"))) {
            verifyDrain(db);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void h2CommitFailureReportsBothWritesAndDoesNotCountEitherAsWritten(CapturedOutput output) {
        try (var db = openH2()) {
            var tx = new DataSourceTransactionManager(db.source) {
                @Override protected void doCommit(DefaultTransactionStatus status) {
                    throw new TransactionSystemException("test commit failure");
                }
            };
            tx.setRollbackOnCommitFailure(true);
            try (var sink = new AsyncEventSink(db.jdbc, tx, 64)) {
                var reporter = reporter(sink, Duration.ofSeconds(5));
                sink.accept(event(0));
                reporter.shutdown();
                var state = sink.getState();
                assertThat(state.writtenEvents()).isZero();
                assertThat(state.writtenStats()).isZero();
                assertThat(state.failedBatches()).isEqualTo(2);
                assertThat(state.lastError()).contains("test commit failure");
            }
            assertThat(db.eventCount()).isZero();
            assertThat(db.partialWindowCount()).isZero();
            assertThat(output.getAll()).contains("Telemetry writer stopped with 2 failed writes");
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void h2ShutdownHasOneDeadlineForThePendingWindowAndWriter(CapturedOutput output) throws Exception {
        try (var db = openH2(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tx = new CommitGate(db.source, true);
            try (var sink = new AsyncEventSink(db.jdbc, tx, 64)) {
                var reporter = reporter(sink, Duration.ofMillis(500));
                try {
                    sink.accept(event(0));
                    await(tx.writerAtCommit);
                    sink.accept(event(1));
                    var shutdown = executor.submit(reporter::shutdown);
                    await(tx.windowAtCommit);
                    shutdown.get(2, TimeUnit.SECONDS);
                    var state = sink.getState();
                    assertThat(state.queueSize()).isZero();
                    assertThat(state.dropped()).isEqualTo(1);
                    assertThat(state.lastError()).contains("1 events discarded, 1 events and 1 direct writes in flight");
                    assertThat(state.writtenEvents()).isZero();
                    assertThat(state.writtenStats()).isZero();
                    assertThat(output.getAll()).contains("Final telemetry window could not be confirmed");
                    sink.close();
                } finally {
                    tx.releaseCommit.countDown();
                }
                await(tx.initialWritesCommitted);
            }
            assertThat(db.eventCount()).isEqualTo(1);
            assertThat(db.partialWindowCount()).isEqualTo(1);
        }
    }

    private static void verifyDrain(Database db) throws Exception {
        var tx = new CommitGate(db.source, false);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var sink = new AsyncEventSink(db.jdbc, tx, 64)) {
            var reporter = reporter(sink, Duration.ofSeconds(5));
            try {
                sink.accept(event(0));
                await(tx.writerAtCommit);
                for (int i = 1; i <= 65; i++) {
                    sink.accept(event(i));
                }
                assertThat(sink.getState().queueSize()).isEqualTo(64);
                assertThat(sink.getState().dropped()).isEqualTo(1);
                var flush = executor.submit(sink::flush);
                var shutdown = executor.submit(reporter::shutdown);
                await(tx.windowCommitted);
                assertThat(db.partialWindowCount()).isEqualTo(1);
                assertThat(sink.getState().writtenEvents()).isZero();
                assertThatThrownBy(() -> flush.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                assertThat(shutdown.isDone()).isFalse();
                tx.releaseCommit.countDown();
                flush.get(5, TimeUnit.SECONDS);
                shutdown.get(5, TimeUnit.SECONDS);
            } finally {
                tx.releaseCommit.countDown();
                reporter.shutdown();
            }
            sink.accept(event(66));
            assertThat(sink.getState().writtenEvents()).isEqualTo(65);
            assertThat(sink.getState().writtenStats()).isEqualTo(1);
            assertThat(sink.getState().dropped()).isEqualTo(2);
            assertThat(sink.getState().failedBatches()).isZero();
        }
        assertThat(db.eventCount()).isEqualTo(65);
        assertThat(db.jdbc.queryForObject("SELECT COUNT(DISTINCT operation) FROM operation_log", Integer.class))
                .isEqualTo(65);
        assertThat(db.partialWindowCount()).isEqualTo(1);
    }

    private static WindowReporter reporter(AsyncEventSink sink, Duration timeout) {
        var store = new PerfCounterStore(60);
        store.record(PerfCounterStore.Scope.ACTION, "shutdown", 1_000_000, null, false);
        return new WindowReporter(store, 60, sink, new Origin("node-test", "run-test", "build-test"), timeout);
    }

    private static TelemetryEvent event(int index) {
        return new TelemetryEvent(EventType.ACTION, "INFO", Instant.now(), 1L, null, null,
                null, "shutdown-" + index, null, null, null, null, false, null, null);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(6, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Database openH2() {
        return new Database("jdbc:h2:mem:shutdown_" + UUID.randomUUID()
                + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static final class CommitGate extends DataSourceTransactionManager {
        final CountDownLatch writerAtCommit = new CountDownLatch(1);
        final CountDownLatch windowAtCommit = new CountDownLatch(1);
        final CountDownLatch windowCommitted = new CountDownLatch(1);
        final CountDownLatch releaseCommit = new CountDownLatch(1);
        final CountDownLatch initialWritesCommitted = new CountDownLatch(2);
        final boolean blockWindow;

        CommitGate(DataSource source, boolean blockWindow) {
            super(source);
            this.blockWindow = blockWindow;
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            boolean window = Thread.currentThread().getName().equals("telemetry-window-reporter");
            (window ? windowAtCommit : writerAtCommit).countDown();
            if (!window || blockWindow) {
                await(releaseCommit);
            }
            super.doCommit(status);
            initialWritesCommitted.countDown();
            if (window) {
                windowCommitted.countDown();
            }
        }
    }

    private static final class Database implements AutoCloseable {
        final String schema = "shutdown_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate root;
        final DriverManagerDataSource source;
        final JdbcTemplate jdbc;

        Database(String url, String user, String password) {
            root = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
            root.execute("CREATE SCHEMA " + schema);
            source = new DriverManagerDataSource(url, user, password);
            source.setSchema(schema);
            jdbc = new JdbcTemplate(source);
            var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                    "hibernate.connection.datasource", source,
                    "hibernate.default_schema", schema,
                    "hibernate.hbm2ddl.auto", "create",
                    "hibernate.hbm2ddl.halt_on_error", "true")).build();
            try (var ignored = new MetadataSources(registry)
                    .addAnnotatedClass(OperationLogEntity.class).addAnnotatedClass(PerfStatsEntity.class)
                    .buildMetadata().buildSessionFactory()) {
                // Match the schema used by the application.
            } catch (RuntimeException e) {
                close();
                throw e;
            } finally {
                StandardServiceRegistryBuilder.destroy(registry);
            }
        }

        int eventCount() {
            return jdbc.queryForObject("SELECT COUNT(*) FROM operation_log", Integer.class);
        }

        int partialWindowCount() {
            return jdbc.queryForObject("SELECT COUNT(*) FROM perf_stats WHERE partial_window = true", Integer.class);
        }

        @Override public void close() {
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
