package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.config.TelemetryAutoConfiguration;
import org.ipro.telemetry.config.TelemetryProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.Shutdown;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class TelemetryShutdownOrderingIT {
    @Test
    void tomcatFinishesHttpBeforeTelemetryDrainsAndSpringDestroysResources() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        List<AggregateStats> windows = new CopyOnWriteArrayList<>();
        var httpStarted = new CountDownLatch(1);
        var finishHttp = new CountDownLatch(1);
        var backgroundStarted = new CountDownLatch(1);
        var finishBackground = new CountDownLatch(1);
        var handlerEntered = new CountDownLatch(1);
        var finishHandler = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        var counters = new PerfCounterStore(60);
        var operations = new OperationContext(counters, () -> "test", operation -> {
            if (operation.getName().equals("background")) {
                handlerEntered.countDown();
                await(finishHandler);
            }
            order.add(operation.getName() + "-complete");
        }, 20);
        var configuration = new TelemetryAutoConfiguration(new TelemetryProperties());

        try (var workers = Executors.newVirtualThreadPerTaskExecutor(); var app = new ServletWebServerApplicationContext()) {
            app.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) closing.countDown();
            });
            app.registerBean(TomcatServletWebServerFactory.class, () -> {
                var factory = new TomcatServletWebServerFactory(0);
                factory.setAddress(InetAddress.getLoopbackAddress());
                factory.setShutdown(Shutdown.GRACEFUL);
                return factory;
            });
            app.registerBean(ServletRegistrationBean.class, () -> new ServletRegistrationBean<>(new HttpServlet() {
                @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws java.io.IOException {
                    try (var operation = operations.beginOperation("http")) {
                        if (!operation.isActive()) throw new IllegalStateException("Accepted HTTP request lost telemetry");
                        httpStarted.countDown();
                        await(finishHttp);
                        response.getWriter().write("finished");
                    }
                }
            }, "/probe"));
            app.registerBean("probeDataSource", SingleConnectionDataSource.class, () ->
                    new SingleConnectionDataSource("jdbc:h2:mem:shutdown_" + UUID.randomUUID(), "sa", "", true) {
                        @Override public void destroy() {
                            order.add("datasource-close");
                            super.destroy();
                        }
                    }, definition -> definition.setDestroyMethodName("destroy"));
            app.registerBean(WindowSink.class, () -> new WindowSink(new JdbcTemplate(app.getBean(SingleConnectionDataSource.class)), order, windows),
                    definition -> { definition.setDependsOn("probeDataSource"); definition.setDestroyMethodName("close"); });
            app.registerBean(WindowReporter.class, () -> configuration.windowReporter(counters, app.getBean(WindowSink.class), operations, "5s"),
                    definition -> { definition.setDependsOn(WindowSink.class.getName()); definition.setDestroyMethodName("shutdown"); });
            app.registerBean(TelemetryShutdownLifecycle.class, () -> configuration.telemetryShutdownLifecycle(operations, "5s"));
            app.refresh();

            try {
                var background = workers.submit(() -> {
                    try (var operation = operations.beginOperation("background")) {
                        if (!operation.isActive()) throw new IllegalStateException("Background operation not tracked");
                        backgroundStarted.countDown();
                        await(finishBackground);
                        var nested = operations.beginFrame("nested-during-stop");
                        if (nested == null) throw new IllegalStateException("Accepted operation lost its nested telemetry");
                        operations.endFrame(nested, 1_000, null);
                    }
                });
                await(backgroundStarted);
                var request = HttpRequest.newBuilder(URI.create("http://localhost:" + app.getWebServer().getPort() + "/probe"))
                        .timeout(Duration.ofSeconds(3)).build();
                try (var client = HttpClient.newHttpClient()) {
                    var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                    try {
                        await(httpStarted);
                        var stopping = workers.submit(app::close);
                        await(closing);
                        assertThat(stopping.isDone()).isFalse();
                        finishHttp.countDown();
                        assertThat(response.get(4, TimeUnit.SECONDS).body()).isEqualTo("finished");
                        awaitAdmissionClosed(operations);
                        assertThatThrownBy(() -> client.send(request, HttpResponse.BodyHandlers.discarding()))
                                .isInstanceOf(java.io.IOException.class);
                        finishBackground.countDown();
                        await(handlerEntered);
                        assertThat(stopping.isDone()).isFalse();
                        assertThat(order).contains("http-complete").doesNotContain("window", "writer-close", "datasource-close");
                        finishHandler.countDown();
                        background.get(5, TimeUnit.SECONDS);
                        stopping.get(5, TimeUnit.SECONDS);
                    } finally {
                        finishHttp.countDown();
                        finishBackground.countDown();
                        finishHandler.countDown();
                    }
                }
                assertThat(order).containsSubsequence("http-complete", "background-complete", "window", "writer-close", "datasource-close");
                assertThat(windows).filteredOn(stats -> "action:background".equals(stats.key())).singleElement()
                        .satisfies(stats -> assertThat(stats.partialWindow()).isTrue());
            } finally {
                finishHttp.countDown();
                finishBackground.countDown();
                finishHandler.countDown();
            }
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void stoppingWaitIsBoundedWhenAnOperationRemainsActive(CapturedOutput output) throws Exception {
        var operations = new OperationContext(new PerfCounterStore(60), () -> "test", op -> {}, 10);
        var held = operations.beginFrame("still-running");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor(); var app = new GenericApplicationContext()) {
            app.registerBean(TelemetryShutdownLifecycle.class, () -> new TelemetryShutdownLifecycle(operations, Duration.ofMillis(30)));
            app.refresh();
            executor.submit(app::close).get(4, TimeUnit.SECONDS);
            assertThat(output.getAll()).contains("with 1 active operations");
            operations.endFrame(held, 1_000, null);
            assertThat(operations.beginFrame("late")).isNull();
        } finally {
            operations.endFrame(held, 1_000, null);
        }
    }

    private static void awaitAdmissionClosed(OperationContext operations) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            var probe = operations.beginFrame("probe");
            if (probe == null) return;
            operations.endFrame(probe, 1_000, null);
            Thread.sleep(10);
        }
        throw new AssertionError("Telemetry admission did not close");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for shutdown test step");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private record WindowSink(JdbcTemplate jdbc, List<String> order, List<AggregateStats> windows) implements EventSink, AutoCloseable {
        @Override public void accept(TelemetryEvent event) { }
        @Override public void acceptDurable(TelemetryEvent event) { }
        @Override public void acceptStats(AggregateStats stats) {
            assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
            windows.add(stats);
            order.add("window");
        }
        @Override public void flush() { }
        @Override public void close() {
            assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
            order.add("writer-close");
        }
    }
}
