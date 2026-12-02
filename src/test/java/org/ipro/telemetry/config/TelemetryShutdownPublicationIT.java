package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.api.TelemetryShutdownPublisher;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.WindowReporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

@ExtendWith(OutputCaptureExtension.class)
class TelemetryShutdownPublicationIT {

    @Test
    void shutdownPublishesStoppedBetweenDrainAndResourceClosureWithACustomHook() {
        try (var app = probeContext()) {
            app.registerBean(RegistryPublication.class, () -> {
                var jdbc = app.getBean(JdbcTemplate.class);
                var source = jdbc.getDataSource();
                new ResourceDatabasePopulator(
                        new FileSystemResource("scripts/telemetry-registry-postgresql.sql")).execute(source);
                var clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
                var identity = new TelemetryRunIdentity("shutdown", TelemetryRunIdentity.Kind.DEV, null);
                return new RegistryPublication(source, clock, identity, app.getBean(EventSink.class),
                        Duration.ofHours(1), Duration.ofHours(2), Duration.ofHours(2), 2, 250, 5);
            });
            app.registerBean(TelemetryShutdownPublisher.class, () -> {
                var jdbc = app.getBean(JdbcTemplate.class);
                var probe = app.getBean(Probe.class);
                return () -> {
                    assertThat(jdbc.queryForList("SELECT state FROM diag_instance", String.class)).containsExactly("STOPPED");
                    probe.order().add("registry-then-custom");
                };
            });
            app.refresh();
            var probe = app.getBean(Probe.class);
            app.close();
            assertThat(probe.order()).containsExactly("flush", "registry-then-custom", "sink-close", "datasource-close");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closesAfterFlushingTheSinkWithAnOptionalPublisher(boolean withPublisher) {
        try (var app = probeContext()) {
            if (withPublisher) {
                app.register(PublisherConfiguration.class);
            }
            app.refresh();
            var probe = app.getBean(Probe.class);
            app.stop();
            assertThat(probe.order()).isEmpty();

            app.close();
            app.close();

            assertThat(probe.order()).containsExactlyElementsOf(withPublisher
                    ? List.of("flush", "publish", "sink-close", "datasource-close")
                    : List.of("flush", "sink-close", "datasource-close"));
        }
    }

    @Test
    void publisherFailureIsLoggedAndResourcesAreClosed(CapturedOutput output) {
        try (var app = probeContext()) {
            app.registerBean(TelemetryShutdownPublisher.class, () -> {
                var probe = app.getBean(Probe.class);
                return () -> {
                    probe.order().add("publish");
                    throw new IllegalStateException("test publication failure");
                };
            });
            app.refresh();
            var probe = app.getBean(Probe.class);

            app.close();

            assertThat(probe.order()).containsExactly("flush", "publish", "sink-close", "datasource-close");
            assertThat(output.getAll()).contains("Telemetry shutdown publication failed", "test publication failure");
        }
    }

    @Test
    void publisherThatIgnoresInterruptionDoesNotBlockResourceClosure(CapturedOutput output) throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        try (var app = probeContext(); var closer = Executors.newVirtualThreadPerTaskExecutor()) {
            TestPropertyValues.of("ipro.telemetry.shutdown-publication-timeout=500ms").applyTo(app);
            app.registerBean(TelemetryShutdownPublisher.class, () -> {
                var probe = app.getBean(Probe.class);
                return () -> {
                    probe.order().add("publish");
                    entered.countDown();
                    try {
                        while (true) {
                            try {
                                release.await();
                                return;
                            } catch (InterruptedException e) {
                                interrupted.countDown();
                            }
                        }
                    } finally {
                        finished.countDown();
                    }
                };
            });
            app.refresh();
            var probe = app.getBean(Probe.class);
            var closing = closer.submit(app::close);
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                closing.get(3, TimeUnit.SECONDS);
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(finished.getCount()).isEqualTo(1);
                assertThat(probe.order()).containsExactly("flush", "publish", "sink-close", "datasource-close");
                assertThat(output.getAll()).contains("Telemetry shutdown publication timed out after PT0.5S");
            } finally {
                release.countDown();
            }
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static AnnotationConfigApplicationContext probeContext() {
        var app = new AnnotationConfigApplicationContext();
        app.register(TelemetryAutoConfiguration.ShutdownConfiguration.class, ProbeConfiguration.class);
        return app;
    }

    private record Probe(List<String> order) {
    }

    @Configuration(proxyBeanMethods = false)
    static class ProbeConfiguration {
        @Bean
        Probe probe() {
            return new Probe(new CopyOnWriteArrayList<>());
        }

        @Bean(destroyMethod = "destroy")
        SingleConnectionDataSource dataSource(Probe probe) {
            return new SingleConnectionDataSource("jdbc:h2:mem:publication_" + UUID.randomUUID(), "sa", "", true) {
                @Override public void destroy() {
                    probe.order().add("datasource-close");
                    super.destroy();
                }
            };
        }

        @Bean
        JdbcTemplate jdbcTemplate(SingleConnectionDataSource dataSource) {
            var jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE TABLE shutdown_probe (partial boolean NOT NULL)");
            return jdbc;
        }

        @Bean(destroyMethod = "close")
        ProbeSink sink(JdbcTemplate jdbc, Probe probe) {
            return new ProbeSink(jdbc, probe);
        }

        @Bean(destroyMethod = "close")
        WindowReporter windowReporter(ProbeSink sink) {
            var store = new PerfCounterStore(60);
            store.record("method:shutdown", 1_000_000);
            return new WindowReporter(store, 60, sink);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PublisherConfiguration {
        @Bean
        TelemetryShutdownPublisher publisher(JdbcTemplate jdbc, Probe probe) {
            return () -> {
                assertThat(jdbc.queryForList("SELECT partial FROM shutdown_probe", Boolean.class)).containsExactly(true);
                probe.order().add("publish");
            };
        }
    }

    private record ProbeSink(JdbcTemplate jdbc, Probe probe) implements EventSink, AutoCloseable {
        @Override public void accept(TelemetryEvent event) { }
        @Override public void acceptDurable(TelemetryEvent event) { }
        @Override public void acceptStats(AggregateStats stats) {
            jdbc.update("INSERT INTO shutdown_probe (partial) VALUES (?)", stats.partialWindow());
        }
        @Override public void flush() {
            probe.order().add("flush");
        }
        @Override public void close() {
            probe.order().add("sink-close");
        }
    }
}
