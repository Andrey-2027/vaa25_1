package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.core.Operation;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.SqlTimingBridge;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.TelemetryRunIdentity.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent;

class TelemetryOriginTest {

    @Test
    void contextsInTheSameJvmShareTheRunIdAndOperationsKeepTheirOwnIds() {
        OperationContext previous = SqlTimingBridge.operationContext();
        try {
            TelemetryProperties properties = new TelemetryProperties();
            properties.setInstanceId("standalone");
            properties.setBuild("");
            var firstBoot = new TelemetryAutoConfiguration(properties);
            OperationContext first = firstBoot.operationContext(new PerfCounterStore(60),
                    () -> "admin", operation -> { });
            Operation a = (Operation) first.beginFrame("first");
            first.endFrame(a, 1_000_000, null);
            Operation b = (Operation) first.beginFrame("second");
            first.endFrame(b, 1_000_000, null);

            var secondBoot = new TelemetryAutoConfiguration(properties);
            OperationContext second = secondBoot.operationContext(new PerfCounterStore(60),
                    () -> "admin", operation -> { });
            Operation c = (Operation) second.beginFrame("after-restart");
            second.endFrame(c, 1_000_000, null);

            assertThat(a.getOrigin().instanceId()).isEqualTo("standalone");
            assertThat(c.getOrigin().instanceId()).isEqualTo(a.getOrigin().instanceId());
            assertThat(b.getOrigin().runId()).isEqualTo(a.getOrigin().runId());
            assertThat(c.getOrigin().runId()).isEqualTo(a.getOrigin().runId());
            assertThat(c.getOrigin().runId()).isEqualTo(new OperationContext(new PerfCounterStore(60),
                    () -> "admin", operation -> { }, 500).origin().runId());
            assertThat(b.getOperationId()).isNotEqualTo(a.getOperationId());
            assertThat(a.getOrigin().build()).isNull();
        } finally {
            SqlTimingBridge.setOperationContext(previous);
        }
    }

    @Test
    void onlyTheApplicationServerSuppliesThePortAndUpdatedFallbackLabel() {
        var properties = new TelemetryProperties();
        var configuration = new TelemetryAutoConfiguration(properties);
        var identity = configuration.telemetryRunIdentity(new DefaultListableBeanFactory()
                .getBeanProvider(BuildProperties.class));
        var counters = new PerfCounterStore(60);
        OperationContext previous = SqlTimingBridge.operationContext();
        try (var application = new ServletWebServerApplicationContext();
             var management = new ServletWebServerApplicationContext()) {
            var context = configuration.operationContext(counters, () -> "admin", operation -> { }, identity);
            var initial = context.origin();
            var listener = configuration.telemetryWebServerListener(application, identity);
            var sink = mock(EventSink.class);
            try (var reporter = configuration.windowReporter(counters, sink, context)) {
                listener.onApplicationEvent(new ServletWebServerInitializedEvent(server(18080), management));
                assertThat(identity.port()).isNull();
                assertThat(initial.instanceId()).isEqualTo(identity.computer());

                listener.onApplicationEvent(new ServletWebServerInitializedEvent(server(24173), application));
                assertThat(identity.port()).isEqualTo(24173);
                assertThat(identity.kind()).isEqualTo(Kind.DEV);
                assertThat(identity.pid()).isEqualTo(ProcessHandle.current().pid());
                var operation = (Operation) context.beginFrame("started");
                context.endFrame(operation, 1_000_000, null);
                assertThat(operation.getOrigin().instanceId()).isEqualTo(identity.computer() + ":24173");
                assertThat(operation.getOrigin().runId()).isEqualTo(initial.runId());
            }
            var rows = ArgumentCaptor.forClass(AggregateStats.class);
            verify(sink).acceptStats(rows.capture());
            assertThat(rows.getValue().runId()).isEqualTo(initial.runId());
            assertThat(rows.getValue().instanceId()).isEqualTo(identity.computer() + ":24173");
        } finally {
            SqlTimingBridge.setOperationContext(previous);
        }
    }

    @Test
    void buildMetadataDistinguishesSnapshotsAndExplicitSettingsTakePrecedence() {
        var properties = new TelemetryProperties();
        properties.setKind(Kind.PROD);
        properties.setInstanceId("workstation");
        var configuration = new TelemetryAutoConfiguration(properties);
        var first = configuration.telemetryRunIdentity(build("2026-11-28T08:00:00Z"));
        var second = configuration.telemetryRunIdentity(build("2026-11-28T08:00:01Z"));
        assertThat(first.origin().build()).isEqualTo("1.0-SNAPSHOT@2026-11-28T08:00:00Z");
        assertThat(second.origin().build()).isNotEqualTo(first.origin().build());
        assertThat(first.kind()).isEqualTo(Kind.PROD);
        first.webServerStarted(21401);
        assertThat(first.origin().instanceId()).isEqualTo("workstation");
        assertThat(first.port()).isEqualTo(21401);

        properties.setBuild("release-42");
        assertThat(configuration.telemetryRunIdentity(build("2026-11-28T08:00:00Z")).origin().build())
                .isEqualTo("release-42");
    }

    @Test
    void independentlyStartedJvmsHaveDifferentRunIds(@TempDir Path temp) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                .replace('\\', '/');
        Path args = Files.writeString(temp.resolve("java.args"),
                "-cp\n\"" + classpath + "\"\n" + RunProbe.class.getName() + "\n");
        assertThat(readRunId(args, temp.resolve("first.log")))
                .isNotEqualTo(readRunId(args, temp.resolve("second.log")));
    }

    private static UUID readRunId(Path args, Path log) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process child = new ProcessBuilder(java.toString(), "@" + args)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(20, TimeUnit.SECONDS)).isTrue();
            String output = Files.readString(log);
            assertThat(child.exitValue()).as(output).isZero();
            String id = output.lines().filter(line -> line.startsWith("run-id=")).findFirst().orElseThrow();
            return UUID.fromString(id.substring("run-id=".length()));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    public static class RunProbe {
        public static void main(String[] args) {
            System.out.println("run-id=" + new TelemetryRunIdentity(null, Kind.DEV, null).origin().runId());
        }
    }

    private static ObjectProvider<BuildProperties> build(String time) {
        var beans = new DefaultListableBeanFactory();
        var metadata = new Properties();
        metadata.setProperty("version", "1.0-SNAPSHOT");
        metadata.setProperty("time", time);
        beans.registerSingleton("buildProperties", new BuildProperties(metadata));
        return beans.getBeanProvider(BuildProperties.class);
    }

    private static WebServer server(int port) {
        var server = mock(WebServer.class);
        when(server.getPort()).thenReturn(port);
        return server;
    }
}
