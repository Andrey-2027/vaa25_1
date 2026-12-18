package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.HttpSessionBindingEvent;

import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.OperationScope;
import org.ipro.telemetry.api.RegistryHealth.State;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.api.TraceLimits;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.UserContext;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.HttpSessionPresenceListener;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.WindowReporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
class TraceSyncProcessesIT {
    private static final int POLL_MS = 100;

    @TempDir Path directory;

    @Test
    void acceptsTraceRecoveryPoolPressureAndFinalPublicationAcrossTwoJvms() throws Exception {
        String schema = "trace_sync_" + UUID.randomUUID().toString().replace("-", "");
        String database = System.getenv("DIAGNOSTICS_TEST_DATABASE_URL");
        String url = database + (database.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        String refusedUrl = "jdbc:postgresql://" + URI.create(database.substring(5)).getRawAuthority()
                + "/missing_" + schema.substring("trace_sync_".length());
        var root = new JdbcTemplate(database(database));
        root.execute("CREATE SCHEMA " + schema);
        try {
            var source = database(url);
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql")).execute(source);
            var jdbc = new JdbcTemplate(source);
            System.out.println("PostgreSQL " + jdbc.queryForObject("SHOW server_version", String.class));
            jdbc.execute("""
                    CREATE TABLE trace_settings (id bigserial PRIMARY KEY, user_id varchar(64) NOT NULL,
                        trace_until timestamptz NOT NULL, created_at timestamptz NOT NULL, created_by varchar(128))
                    """);
            try (var writer = new Jvm("writer", url, refusedUrl); var reader = new Jvm("reader", url, refusedUrl)) {
                UUID writerId = UUID.fromString(writer.request("id"));
                UUID readerId = UUID.fromString(reader.request("id"));
                assertThat(writerId).isNotEqualTo(readerId);
                writer.awaitState("ONLINE|false|false|[]");
                reader.awaitState("ONLINE|false|false|[]");
                assertThat(jdbc.queryForList("SELECT run_id FROM diag_instance WHERE state = 'UP'", UUID.class))
                        .containsExactlyInAnyOrder(writerId, readerId);
                assertThat(jdbc.queryForList("""
                        SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema()
                        """, String.class)).containsExactlyInAnyOrder("diag_instance", "diag_session", "trace_settings");
                writer.request("start-root");
                Supplier<Integer> instanceRoots = () -> jdbc.queryForObject(
                        "SELECT running_count FROM diag_instance WHERE run_id = ?", Integer.class, writerId);
                awaitCount(instanceRoots, 1);
                assertThat(jdbc.queryForObject("SELECT operation_details FROM diag_instance WHERE run_id = ?",
                        String.class, writerId)).contains("test:background");
                assertThat(jdbc.queryForObject("SELECT running_count FROM diag_instance WHERE run_id = ?",
                        Integer.class, readerId)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM diag_session", Integer.class)).isZero();
                writer.request("finish-root");
                awaitCount(instanceRoots, 0);

                writer.request("start-session-root");
                awaitCount(() -> jdbc.queryForObject("""
                        SELECT count(*) FROM diag_session WHERE run_id = ? AND state = 'ACTIVE' AND running_count = 1
                        """, Integer.class, writerId), 1);
                assertThat(instanceRoots.get()).isZero();
                writer.request("logout");
                awaitCount(instanceRoots, 1);
                assertThat(jdbc.queryForObject("SELECT operation_details FROM diag_instance WHERE run_id = ?",
                        String.class, writerId)).contains("test:report");
                assertThat(jdbc.queryForObject("SELECT state FROM diag_session WHERE run_id = ?",
                        String.class, writerId)).isEqualTo("ENDED");
                writer.request("finish-root");
                awaitCount(instanceRoots, 0);
                propagate(writer, reader, "start-user", "ONLINE|true|false|[alice]");
                propagate(writer, reader, "start-all", "ONLINE|true|true|[*, alice]");
                propagate(writer, reader, "stop-user", "ONLINE|true|true|[*]");
                reader.request("offline");
                reader.awaitState("UNAVAILABLE|true|true|[*]");
                assertThat(reader.request("error")).contains("3D000");
                writer.request("stop-all-window");
                assertThat(reader.request("state")).isEqualTo("UNAVAILABLE|true|true|[*]");
                propagate(reader, reader, "online", "ONLINE|false|false|[]");

                propagate(writer, reader, "start-all", "ONLINE|true|true|[*]");
                int beforeHold = Integer.parseInt(reader.request("borrows"));
                reader.request("hold-pool");
                reader.awaitState("UNAVAILABLE|true|true|[*]");
                assertThat(reader.request("error")).contains("SQLTransientConnectionException");
                long heldVersion = version(jdbc, readerId);
                reader.awaitBorrowCount(beforeHold + 3);
                assertThat(version(jdbc, readerId)).isEqualTo(heldVersion);
                assertThat(reader.request("foreground-reads")).isEqualTo("0");
                writer.request("stop-all-window");
                propagate(reader, reader, "release-pool", "ONLINE|false|false|[]");
                assertThat(version(jdbc, readerId)).isGreaterThan(heldVersion);
                String[] gaps = reader.awaitCadence().split(":");
                for (String gap : gaps) {
                    assertThat(Long.parseLong(gap)).isGreaterThanOrEqualTo(POLL_MS);
                }
                System.out.println("Heartbeat gaps after pool recovery (ms): " + List.of(gaps));

                reader.request("pause-heartbeat");
                reader.request("shutdown");
                assertThat(jdbc.queryForObject("SELECT state FROM diag_instance WHERE run_id = ? AND ended_at IS NOT NULL",
                        String.class, readerId)).isEqualTo("STOPPED");
                long stoppedVersion = version(jdbc, readerId);
                reader.request("resume-heartbeat");
                assertThat(reader.request("late-update")).isEqualTo("0");
                assertThat(version(jdbc, readerId)).isEqualTo(stoppedVersion);
                assertThat(jdbc.queryForObject("SELECT state FROM diag_instance WHERE run_id = ?",
                        String.class, readerId)).isEqualTo("STOPPED");
                assertThat(jdbc.queryForObject("SELECT state FROM diag_instance WHERE run_id = ?",
                        String.class, writerId)).isEqualTo("UP");
            }
        } finally {
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static void propagate(Jvm from, Jvm to, String command, String state) throws Exception {
        long start = System.nanoTime();
        from.request(command);
        to.awaitState(state);
        System.out.printf("%s converged within %d ms%n", command, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private static long version(JdbcTemplate jdbc, UUID runId) {
        return jdbc.queryForObject("SELECT snapshot_version FROM diag_instance WHERE run_id = ?", Long.class, runId);
    }

    private static void awaitCount(Supplier<Integer> query, int expected) throws InterruptedException {
        Integer actual;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            actual = query.get();
            if (actual != null && actual == expected) return;
            Thread.sleep(30);
        } while (System.nanoTime() - deadline < 0);
        assertThat(actual).isEqualTo(expected);
    }

    private final class Jvm implements AutoCloseable {
        private final String name;
        private final Process process;
        private final BufferedWriter commands;
        private int sequence;

        Jvm(String name, String url, String refusedUrl) throws IOException {
            this.name = name;
            var args = directory.resolve(name + ".args");
            String classpath = System.getProperty("surefire.test.class.path").replace('\\', '/');
            Files.writeString(args, "-cp\n\"" + classpath + "\"\n" + Worker.class.getName() + "\n" + name + "\n");
            var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args);
            command.environment().put("TRACE_SYNC_TEST_URL", url);
            command.environment().put("TRACE_SYNC_TEST_REFUSED_URL", refusedUrl);
            command.environment().put("TRACE_SYNC_TEST_DIR", directory.toString());
            command.redirectErrorStream(true).redirectOutput(directory.resolve(name + ".log").toFile());
            process = command.start();
            commands = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));
        }

        String request(String command) throws Exception {
            int id = ++sequence;
            commands.write(id + " " + command + "\n");
            commands.flush();
            var reply = directory.resolve(name + "." + id);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (!Files.exists(reply)) {
                if (!process.isAlive() || System.nanoTime() - deadline >= 0) {
                    throw new AssertionError("Waiting for " + name + " " + command + ": "
                            + Files.readString(directory.resolve(name + ".log")));
                }
                Thread.sleep(20);
            }
            return Files.readString(reply);
        }

        void awaitBorrowCount(int expected) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            int actual = Integer.parseInt(request("borrows"));
            while (actual < expected && System.nanoTime() - deadline < 0) {
                Thread.sleep(40);
                actual = Integer.parseInt(request("borrows"));
            }
            assertThat(actual).isGreaterThanOrEqualTo(expected);
        }

        String awaitCadence() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String reply = request("cadence");
            while (reply.isEmpty() && System.nanoTime() - deadline < 0) {
                Thread.sleep(30);
                reply = request("cadence");
            }
            assertThat(reply).isNotEmpty();
            return reply;
        }

        void awaitState(String expected) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            String actual = request("state");
            while (!expected.equals(actual) && System.nanoTime() - deadline < 0) {
                Thread.sleep(30);
                actual = request("state");
            }
            assertThat(actual).isEqualTo(expected);
        }

        @Override
        public void close() throws Exception {
            try {
                commands.close();
            } finally {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static DriverManagerDataSource database(String url) {
        return new DriverManagerDataSource(url, System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private static final class AcceptanceSource extends DelegatingDataSource {
        private final DriverManagerDataSource refused = database(System.getenv("TRACE_SYNC_TEST_REFUSED_URL"));
        private final AtomicInteger borrows = new AtomicInteger();
        private final AtomicInteger foreground = new AtomicInteger();
        private final List<Long> cadence = new CopyOnWriteArrayList<>();
        private volatile boolean offline;
        private volatile boolean recordCadence;
        private volatile HeartbeatPause pause;

        AcceptanceSource(HikariDataSource pool) {
            super(pool);
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (!Thread.currentThread().getName().equals("telemetry-registry-publisher")) {
                foreground.incrementAndGet();
                return super.getConnection();
            }
            borrows.incrementAndGet();
            if (offline) {
                return refused.getConnection();
            }
            if (recordCadence && cadence.size() < 3) {
                cadence.add(System.nanoTime());
            }
            HeartbeatPause gate = pause;
            if (gate != null && gate.claimed.compareAndSet(false, true)) {
                gate.entered.countDown();
                gate.resume.acquireUninterruptibly();
                // Simulate a JDBC request that resumes after the cancellation requested at shutdown.
                Thread.interrupted();
                return gate.observe(super.getConnection());
            }
            return super.getConnection();
        }

        String measuredGaps() {
            if (cadence.size() < 3) {
                return "";
            }
            return TimeUnit.NANOSECONDS.toMillis(cadence.get(1) - cadence.get(0)) + ":"
                    + TimeUnit.NANOSECONDS.toMillis(cadence.get(2) - cadence.get(1));
        }
    }

    private static final class HeartbeatPause {
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final Semaphore resume = new Semaphore(0);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicInteger updated = new AtomicInteger(-1);

        Connection observe(Connection connection) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        try {
                            Object result = invoke(connection, method, args);
                            if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                                    && sql.startsWith("UPDATE diag_instance")) {
                                return observeUpdate((PreparedStatement) result);
                            }
                            return result;
                        } finally {
                            if (method.getName().equals("close")) {
                                finished.countDown();
                            }
                        }
                    });
        }

        private PreparedStatement observeUpdate(PreparedStatement statement) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                        Object result = invoke(statement, method, args);
                        if (method.getName().equals("executeUpdate")) {
                            updated.compareAndSet(-1, (Integer) result);
                        }
                        return result;
                    });
        }

        private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException cause) {
                throw cause.getCause();
            }
        }
    }

    public static final class Worker {
        public static void main(String[] args) throws Exception {
            SecurityContextHolder.getContext().setAuthentication(
                    org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated("operator",null,
                            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
            String name = args[0];
            var directory = Path.of(System.getenv("TRACE_SYNC_TEST_DIR"));
            var sink = new EventSink() {
                @Override public void accept(TelemetryEvent event) { }
                @Override public void acceptDurable(TelemetryEvent event) { }
                @Override public void acceptStats(AggregateStats stats) { }
                @Override public void flush() { }
            };
            var config = new TelemetryAutoConfiguration(new TelemetryProperties());
            var poolConfig = new HikariConfig();
            poolConfig.setDataSource(database(System.getenv("TRACE_SYNC_TEST_URL")));
            poolConfig.setPoolName("trace-sync-" + name);
            poolConfig.setMaximumPoolSize(1);
            poolConfig.setConnectionTimeout(350);
            try (var pool = new HikariDataSource(poolConfig); var context = new AnnotationConfigApplicationContext();
                 var commands = new Scanner(System.in)) {
                var source = new AcceptanceSource(pool);
                var jdbc = new JdbcTemplate(source);
                var clock = new DbClock(source, Duration.ofSeconds(10), Duration.ofSeconds(2), 2);
                var identity = new TelemetryRunIdentity(name, TelemetryRunIdentity.Kind.DEV, "trace-sync-test");
                var trace = config.createTraceService(jdbc, sink, clock, "true", true);
                var presence = config.localPresenceRegistry(clock);
                var sessions = new HttpSessionPresenceListener(presence);
                var operations = new OperationContext(identity, new PerfCounterStore(60), UserContext.defaultInstance(),
                        operation -> { }, 32, TraceLimits.DEFAULT, false, presence);
                var registry = config.registryPublication(jdbc, clock, identity, sink, trace, presence,
                        POLL_MS + "ms", "3s", "400ms", 2, 250, 5, "7d");
                context.register(TelemetryAutoConfiguration.ShutdownConfiguration.class);
                context.registerBean(RegistryPublication.class, () -> registry);
                context.registerBean(WindowReporter.class, () -> new WindowReporter(new PerfCounterStore(60), 60, sink));
                context.refresh();
                Connection held = null;
                OperationScope root = null;
                HttpSessionBindingEvent login = null;
                try {
                    while (commands.hasNextLine()) {
                        String[] request = commands.nextLine().split(" ", 2);
                        String result = "ok";
                        switch (request[1]) {
                            case "id" -> result = identity.origin().runId();
                            case "start-root" -> root = operations.beginOperation("test:background");
                            case "start-session-root" -> {
                                login = login(sessions);
                                try (var binding = SessionKeys.bind(SessionKeys.read(login.getSession()::getAttribute))) {
                                    root = operations.beginOperation("test:report");
                                }
                            }
                            case "logout" -> {
                                login.getSession().invalidate();
                                sessions.attributeRemoved(login);
                            }
                            case "finish-root" -> {
                                root.close();
                                root = null;
                            }
                            case "start-user" -> trace.startTrace("alice", 2);
                            case "stop-user" -> trace.stopTrace("alice");
                            case "start-all" -> trace.startTraceForAll(2);
                            case "stop-all-window" -> trace.stopTrace(TraceService.ALL_USERS);
                            case "offline" -> source.offline = true;
                            case "online" -> source.offline = false;
                            case "error" -> result = String.valueOf(registry.health().error());
                            case "borrows" -> result = String.valueOf(source.borrows.get());
                            case "hold-pool" -> held = pool.getConnection();
                            case "foreground-reads" -> {
                                int before = source.foreground.get();
                                assertThat(trace.isTraceActive("bob")).isTrue();
                                assertThat(trace.activeTraces()).hasSize(1);
                                result = String.valueOf(source.foreground.get() - before);
                            }
                            case "release-pool" -> {
                                source.recordCadence = true;
                                held.close();
                                held = null;
                            }
                            case "cadence" -> result = source.measuredGaps();
                            case "pause-heartbeat" -> {
                                source.pause = new HeartbeatPause();
                                assertThat(source.pause.entered.await(4, TimeUnit.SECONDS)).isTrue();
                            }
                            case "shutdown" -> context.close();
                            case "resume-heartbeat" -> source.pause.resume.release();
                            case "late-update" -> {
                                assertThat(source.pause.finished.await(4, TimeUnit.SECONDS)).isTrue();
                                result = String.valueOf(source.pause.updated.get());
                            }
                            case "state" -> {
                                State state = registry.health().state();
                                result = state + "|" + trace.isTraceActive("alice") + "|" + trace.isTraceActive("bob")
                                        + "|" + trace.activeTraces().stream().map(TraceService.TraceWindow::userId).sorted().toList();
                            }
                            default -> throw new IllegalArgumentException(request[1]);
                        }
                        var temp = Files.writeString(directory.resolve(name + ".pending"), result);
                        Files.move(temp, directory.resolve(name + "." + request[0]), StandardCopyOption.ATOMIC_MOVE);
                    }
                } finally {
                    if (root != null) root.close();
                    if (source.pause != null) {
                        source.pause.resume.release();
                    }
                    if (held != null) {
                        held.close();
                    }
                }
            }
        }

        private static HttpSessionBindingEvent login(HttpSessionPresenceListener listener) {
            var request = new MockHttpServletRequest();
            var session = request.getSession();
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                    SecurityContextHolder.getContext());
            var event = new HttpSessionBindingEvent[1];
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                SessionKeys.startInteractiveLogin((name, value) -> {
                    session.setAttribute(name, value);
                    event[0] = new HttpSessionBindingEvent(session, name, value);
                    listener.attributeAdded(event[0]);
                });
                return event[0];
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        }
    }
}
