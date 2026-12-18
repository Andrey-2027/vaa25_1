package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TraceLimits;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.WindowConflictException;
import org.ipro.telemetry.model.TraceSettingsEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
class AddressedTraceProcessesIT {
    @TempDir Path directory;
    @Test void exactSessionIsAppliedAcrossTwoRealJvmsAndOldRootsKeepTheirWindow() throws Exception {
        var old = SecurityContextHolder.getContext();
        try (var db = new FieldAuditTransactionsIT.Fixture(true, System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"), TraceSettingsEntity.class)) {
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-trace-windows-prepare-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-trace-windows-finalize-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-trace-application-postgresql.sql")).execute(db.source);
            var clock = new DbClock(db.source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
            var trace = new TraceServiceImpl(db.jdbc, () -> db.sink, true, clock, true, true, new LocalPresenceRegistry(clock));
            var auth = SecurityContextHolder.createEmptyContext();
            auth.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(auth);
            try (var a = new Jvm("A", db.schema); var b = new Jvm("B", db.schema)) {
                String[] addressA = a.request("id").split("\\|");
                String[] addressB = b.request("id").split("\\|");
                assertThat(addressA[0]).isNotEqualTo(addressB[0]);
                a.await("effective1", "none"); b.await("effective1", "none");
                // First successful exchange has published the session address and capability.
                awaitSessions(db.jdbc);
                var user = trace.startWindow(Scope.user("alice"), 5);
                var scope = Scope.session(UUID.fromString(addressA[0]), UUID.fromString(addressA[1]), "alice");
                var first = trace.startWindow(scope, 2);
                a.await("effective1", first.windowId().toString());
                a.await("effective2", user.windowId().toString()); b.await("effective1", user.windowId().toString());
                awaitApplication(db.jdbc, UUID.fromString(addressA[1]), first.windowId());
                awaitApplication(db.jdbc, UUID.fromString(addressB[1]), user.windowId());
                assertThat(a.request("begin")).isEqualTo(first.windowId().toString());
                var next = trace.replaceWindow(scope, first.windowId(), 3);
                a.await("effective1", next.windowId().toString());
                awaitApplication(db.jdbc, UUID.fromString(addressA[1]), next.windowId());
                assertThat(a.request("root")).isEqualTo(first.windowId().toString());
                assertThatThrownBy(() -> trace.stopWindow(scope, first.windowId())).isInstanceOf(WindowConflictException.class);
                trace.stopWindow(scope, next.windowId()); a.await("effective1", user.windowId().toString());
                awaitApplication(db.jdbc, UUID.fromString(addressA[1]), user.windowId());
                assertThat(a.request("root")).isEqualTo(first.windowId().toString());
                assertThat(a.request("end")).isEqualTo("ok");
                assertThat(a.request("begin")).isEqualTo(user.windowId().toString());
                a.request("end");
                System.out.println("Addressed TRACE two JVMs: " + addressA[0] + " / " + addressB[0]);
            }
        } finally { SecurityContextHolder.setContext(old); }
    }
    private void awaitSessions(JdbcTemplate jdbc) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE state='ACTIVE'", Integer.class) != 4) {
            if (System.nanoTime() > deadline) throw new AssertionError("Workers did not publish four sessions");
            Thread.sleep(30);
        }
    }
    private void awaitApplication(JdbcTemplate jdbc, UUID session, UUID expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!expected.equals(jdbc.queryForObject("SELECT applied_trace_window_id FROM diag_session WHERE session_key=?", UUID.class, session))) {
            if (System.nanoTime() > deadline) throw new AssertionError("Worker did not publish the exact applied window");
            Thread.sleep(30);
        }
        assertThat(jdbc.queryForObject("SELECT trace_applied_at FROM diag_session WHERE session_key=?", java.time.OffsetDateTime.class, session)).isNotNull();
    }
    private final class Jvm implements AutoCloseable {
        final String name; final Process process; final BufferedWriter commands; int sequence;
        Jvm(String name, String schema) throws Exception {
            this.name = name;
            Path args = directory.resolve(name + ".args");
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")).replace('\\', '/');
            Files.writeString(args, "-Dfile.encoding=UTF-8\n-cp\n\"" + classpath + "\"\n" + Worker.class.getName()
                    + "\n" + schema + "\n\"" + directory.toString().replace('\\', '/') + "\"\n" + name + "\n");
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args)
                    .redirectErrorStream(true).redirectOutput(directory.resolve(name+".log").toFile()).start();
            commands = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }
        String request(String command) throws Exception {
            int id = ++sequence; commands.write(id + " " + command + "\n"); commands.flush();
            Path reply = directory.resolve(name + "." + id); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(reply)) {
                if (!process.isAlive() || System.nanoTime() > deadline) throw new AssertionError(Files.readString(directory.resolve(name+".log")));
                Thread.sleep(20);
            }
            return Files.readString(reply);
        }
        void await(String command, String expected) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8); String actual;
            do {
                actual = request(command); if (expected.equals(actual)) return;
                Thread.sleep(30);
            } while (System.nanoTime() < deadline);
            assertThat(actual).isEqualTo(expected);
        }
        public void close() throws Exception {
            commands.close();
            if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }
    public static final class Worker {
        public static void main(String[] args) throws Exception {
            var source = new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                    System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
            source.setSchema(args[0]); var jdbc = new JdbcTemplate(source);
            var clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
            var identity = new TelemetryRunIdentity(args[2], TelemetryRunIdentity.Kind.DEV, "addressed-process-test");
            var presence = new LocalPresenceRegistry(clock); UUID first = UUID.randomUUID(), second = UUID.randomUUID();
            presence.login(first, "alice", () -> true); presence.login(second, "alice", () -> true);
            EventSink sink = NoopEventSink.INSTANCE;
            var trace = new TraceServiceImpl(jdbc, () -> sink, true, clock, true, true, presence);
            var publisher = new RegistryPublication(source, clock, identity, sink, Duration.ofMillis(100),
                    Duration.ofSeconds(3), Duration.ofSeconds(1), 2, 500, 5, trace, Duration.ofDays(7), presence);
            var operations = new OperationContext(identity, new PerfCounterStore(60), () -> "alice", op -> { }, 64,
                    TraceLimits.DEFAULT, true, presence, trace);
            UUID run = UUID.fromString(identity.origin().runId()); Operation root = null;
            try (var commands = new Scanner(System.in, StandardCharsets.UTF_8)) {
                publisher.start();
                while (commands.hasNextLine()) {
                    String[] command = commands.nextLine().split(" ", 2); String result;
                    switch (command[1]) {
                        case "id" -> result = run + "|" + first + "|" + second;
                        case "effective1", "effective2" -> {
                            var window = trace.effectiveWindow("alice", run, command[1].equals("effective1") ? first : second);
                            result = window == null ? "none" : window.windowId().toString();
                        }
                        case "begin" -> {
                            try (var bound = SessionKeys.bind(first)) { root = (Operation) operations.beginFrame("process-root"); }
                            result = root.getTraceWindow() == null ? "none" : root.getTraceWindow().windowId().toString();
                        }
                        case "root" -> result = root.getTraceWindow().windowId().toString();
                        case "end" -> { operations.endFrame(root, 1_000_000, null); root = null; result = "ok"; }
                        default -> throw new IllegalArgumentException(command[1]);
                    }
                    Path reply = Path.of(args[1], args[2] + "." + command[0]);
                    Path pending = reply.resolveSibling(reply.getFileName() + ".pending");
                    Files.writeString(pending, result); Files.move(pending, reply);
                }
            } finally { publisher.publishOnShutdown(); publisher.destroy(); }
        }
    }
}
