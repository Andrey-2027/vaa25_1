package org.ip.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.apache.catalina.startup.Tomcat;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.core.AsyncEventSink;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.ipro.telemetry.core.MaintenancePolicyServiceImpl;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.WebAttributes;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

/**
 * Two-JVM component checks of admission ordering and capability on PostgreSQL.
 * Uses production policy/provider code with a probe servlet. Application security chains
 * and Vaadin rendering are verified separately, including MaintenanceAdmissionIT.
 *
 * <p>Requires an explicitly configured isolated PostgreSQL stand via
 * {@code DIAGNOSTICS_TEST_DATABASE_URL/USER/PASSWORD}.</p>
 */
class MaintenanceAdmissionProcessesIT {

    @TempDir Path directory;
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void twoJvmsCoverBothAdmissionOrdersAdminRaceLiveSessionRestartPoolFailClosedAndCapability() throws Exception {
        String schema = "maint_proc_" + UUID.randomUUID().toString().replace("-", "");
        var adminRoot = new JdbcTemplate(baseSource());
        adminRoot.execute("CREATE SCHEMA " + schema);
        var source = schemaSource(schema);
        var jdbc = new JdbcTemplate(source);
        try {
            new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-maintenance-postgresql.sql"))
                    .execute(source);
            createOperationLog(jdbc);
            jdbc.execute("CREATE TABLE business_probe(id integer PRIMARY KEY, saved_value integer NOT NULL)");
            jdbc.update("INSERT INTO business_probe(id, saved_value) VALUES (1, 0)");

            try (var jvmB = new Jvm("B", schema, true, true, 4)) {
                String[] infoB = jvmB.request("info").split("\\|");
                UUID runB = UUID.fromString(infoB[1]);
                String urlB = infoB[0];

                String aliceKey1;
                String aliceCookie1;

                try (var jvmA = new Jvm("A", schema, true, true, 4)) {
                    String[] infoA = jvmA.request("info").split("\\|");
                    UUID runA = UUID.fromString(infoA[1]);
                    String urlA = infoA[0];
                    assertThat(runA).isNotEqualTo(runB);

                    // 1) Capability MAINTENANCE_GATE published by both JVMs with 0 publisher SQL to diag_maintenance.
                    await(() -> jdbc.queryForObject(
                            "SELECT count(*) FROM diag_instance WHERE run_id IN (?, ?) AND capabilities LIKE '%MAINTENANCE_GATE%'",
                            Integer.class, runA, runB) == 2);
                    assertThat(Integer.parseInt(jvmA.request("policy-sql-count"))).isZero();
                    assertThat(Integer.parseInt(jvmB.request("policy-sql-count"))).isZero();

                    // 2) Order A (P46): JVM-A reads OPEN, pauses before finishing login; JVM-B commits LOGIN_BLOCKED
                    //    immediately without waiting for JVM-A (no FOR SHARE / held lock).
                    assertThat(jvmA.request("arm-after-read")).isEqualTo("ok");
                    var orderALogin = client.sendAsync(
                            formLoginRequest(urlA, "alice", "user-pass"),
                            HttpResponse.BodyHandlers.ofString());
                    await(() -> jvmA.request("pause-state").equals("HELD_AFTER_READ"));

                    // Verify no row lock on diag_maintenance is held by JVM-A while paused.
                    String blockOrderA = jvmB.request("change 1 LOGIN_BLOCKED admin-b Техработы_A");
                    assertThat(blockOrderA).startsWith("OK|2|LOGIN_BLOCKED");

                    // Release JVM-A -> already-read OPEN login completes and gets sessionKey K1.
                    assertThat(jvmA.request("release")).isEqualTo("ok");
                    HttpResponse<String> aliceResp = orderALogin.get(10, TimeUnit.SECONDS);
                    assertThat(aliceResp.statusCode()).isEqualTo(200);
                    aliceKey1 = aliceResp.body().trim();
                    assertThat(UUID.fromString(aliceKey1)).isNotNull();
                    aliceCookie1 = extractCookie(aliceResp);

                    // Next new login on both JVMs is blocked (interactive + Basic 503).
                    HttpResponse<String> bobBlockedA = send(formLoginRequest(urlA, "bob", "user-pass"));
                    assertThat(bobBlockedA.statusCode()).isEqualTo(403);
                    assertThat(bobBlockedA.body()).contains("BLOCKED").contains("Техработы_A");
                    HttpResponse<String> bobBasicB = send(basicRequest(urlB, "bob", "user-pass"));
                    assertThat(bobBasicB.statusCode()).isEqualTo(503);
                    assertThat(bobBasicB.body()).contains("MAINTENANCE_LOGIN_BLOCKED").contains("Техработы_A");
                    assertThat(bobBasicB.headers().firstValue("Set-Cookie")).isEmpty();

                    // 3) Live session preservation (P43): existing session K1 works and logs out without reading policy.
                    int policySqlBeforeWork = Integer.parseInt(jvmA.request("policy-sql-count"));
                    HttpResponse<String> workResp = send(getRequest(urlA + "/work", aliceCookie1));
                    assertThat(workResp.statusCode()).isEqualTo(200);
                    assertThat(jdbc.queryForObject("SELECT saved_value FROM business_probe WHERE id=1", Integer.class))
                            .isEqualTo(1);
                    HttpResponse<String> logoutResp = send(postEmpty(urlA + "/logout", aliceCookie1));
                    assertThat(logoutResp.statusCode()).isEqualTo(200);
                    assertThat(Integer.parseInt(jvmA.request("policy-sql-count"))).isEqualTo(policySqlBeforeWork);

                    // Re-login after logout while LOGIN_BLOCKED is rejected on both JVMs.
                    assertThat(send(formLoginRequest(urlA, "alice", "user-pass")).statusCode()).isEqualTo(403);
                    assertThat(send(formLoginRequest(urlB, "alice", "user-pass")).statusCode()).isEqualTo(403);

                    // 4) Order B (P42, P46, P48): JVM-A pauses after password check and BEFORE reading policy;
                    //    JVM-B commits LOGIN_BLOCKED; releasing JVM-A rejects bob immediately.
                    assertThat(jvmB.request("change 2 OPEN admin-b Пауза")).startsWith("OK|3|OPEN");
                    assertThat(jvmA.request("arm-before-read")).isEqualTo("ok");
                    var orderBLogin = client.sendAsync(
                            formLoginRequest(urlA, "bob", "user-pass"),
                            HttpResponse.BodyHandlers.ofString());
                    await(() -> jvmA.request("pause-state").equals("HELD_BEFORE_READ"));

                    assertThat(jvmB.request("change 3 LOGIN_BLOCKED admin-b Техработы_B"))
                            .startsWith("OK|4|LOGIN_BLOCKED");
                    assertThat(jvmA.request("release")).isEqualTo("ok");

                    HttpResponse<String> bobOrderB = orderBLogin.get(10, TimeUnit.SECONDS);
                    assertThat(bobOrderB.statusCode()).isEqualTo(403);
                    assertThat(bobOrderB.body()).contains("BLOCKED").contains("Техработы_B");
                    assertThat(bobOrderB.body()).contains("sessionKey=null").contains("auth=null");

                    // Bad password returns 401 without revealing maintenance reason.
                    HttpResponse<String> wrongPassBasic = send(basicRequest(urlA, "bob", "wrong-pass"));
                    assertThat(wrongPassBasic.statusCode()).isEqualTo(401);
                    assertThat(wrongPassBasic.body()).doesNotContain("Техработы_B");

                    // Confirmed ROLE_ADMIN passes on both JVMs; Basic enforces application permission (403 without grant).
                    HttpResponse<String> adminLoginA = send(formLoginRequest(urlA, "admin-a", "admin-pass"));
                    assertThat(adminLoginA.statusCode()).isEqualTo(200);
                    assertThat(UUID.fromString(adminLoginA.body().trim())).isNotNull();
                    assertThat(send(basicRequest(urlB, "admin-b", "admin-pass")).statusCode()).isEqualTo(403);

                    // 5) Concurrent administrator CAS race across JVM-A and JVM-B (P46).
                    int auditBeforeRace = jdbc.queryForObject(
                            "SELECT count(*) FROM operation_log WHERE operation = 'MaintenancePolicy.CHANGED'",
                            Integer.class);
                    try (var pool = Executors.newFixedThreadPool(2)) {
                        var startRace = new CountDownLatch(1);
                        var fA = pool.submit(() -> {
                            startRace.await(5, TimeUnit.SECONDS);
                            return jvmA.request("change 4 LOGIN_BLOCKED admin-a Гонка_A");
                        });
                        var fB = pool.submit(() -> {
                            startRace.await(5, TimeUnit.SECONDS);
                            return jvmB.request("change 4 LOGIN_BLOCKED admin-b Гонка_B");
                        });
                        startRace.countDown();
                        String rA = fA.get(10, TimeUnit.SECONDS);
                        String rB = fB.get(10, TimeUnit.SECONDS);
                        List<String> outcomes = List.of(rA, rB);
                        assertThat(outcomes.stream().filter(s -> s.startsWith("OK|5|")).count()).isEqualTo(1);
                        assertThat(outcomes.stream().filter(s -> s.startsWith("CONFLICT|4|5")).count()).isEqualTo(1);
                    }
                    int auditAfterRace = jdbc.queryForObject(
                            "SELECT count(*) FROM operation_log WHERE operation = 'MaintenancePolicy.CHANGED'",
                            Integer.class);
                    assertThat(auditAfterRace).isEqualTo(auditBeforeRace + 1);
                }

                // 6) Replay migration and start fresh JVM-C while LOGIN_BLOCKED (P42, P44).
                var rowBeforeReplay = jdbc.queryForMap("SELECT * FROM diag_maintenance WHERE policy_id = 1");
                new ResourceDatabasePopulator(
                        new FileSystemResource("scripts/telemetry-maintenance-postgresql.sql"))
                        .execute(source);
                assertThat(jdbc.queryForMap("SELECT * FROM diag_maintenance WHERE policy_id = 1"))
                        .isEqualTo(rowBeforeReplay);

                try (var jvmC = new Jvm("C", schema, true, true, 4)) {
                    String[] infoC = jvmC.request("info").split("\\|");
                    String urlC = infoC[0];
                    UUID runC = UUID.fromString(infoC[1]);
                    await(() -> jdbc.queryForObject(
                            "SELECT count(*) FROM diag_instance WHERE run_id = ? AND capabilities LIKE '%MAINTENANCE_GATE%'",
                            Integer.class, runC) == 1);

                    // First login on freshly started JVM-C is blocked; admin enters.
                    assertThat(send(formLoginRequest(urlC, "alice", "user-pass")).statusCode()).isEqualTo(403);
                    assertThat(send(basicRequest(urlC, "alice", "user-pass")).statusCode()).isEqualTo(503);
                    assertThat(send(formLoginRequest(urlC, "admin-a", "admin-pass")).statusCode()).isEqualTo(200);

                    // Explicit OPEN from JVM-B restores login on JVM-C with a new sessionKey.
                    assertThat(jvmB.request("change 5 OPEN admin-b Работы_завершены")).startsWith("OK|6|OPEN");
                    HttpResponse<String> aliceReopen = send(formLoginRequest(urlC, "alice", "user-pass"));
                    assertThat(aliceReopen.statusCode()).isEqualTo(200);
                    assertThat(aliceReopen.body().trim()).isNotEqualTo(aliceKey1);
                    assertThat(send(basicRequest(urlC, "alice", "user-pass")).statusCode()).isEqualTo(200);

                    // 7) Fail-closed on missing policy row (P45): regular user gets UNAVAILABLE / 503; admin still enters.
                    jdbc.update("DELETE FROM diag_maintenance");
                    HttpResponse<String> missingRowForm = send(formLoginRequest(urlC, "alice", "user-pass"));
                    assertThat(missingRowForm.statusCode()).isEqualTo(503);
                    assertThat(missingRowForm.body()).contains("UNAVAILABLE").doesNotContain("SQL").doesNotContain("diag_maintenance");
                    HttpResponse<String> missingRowBasic = send(basicRequest(urlC, "alice", "user-pass"));
                    assertThat(missingRowBasic.statusCode()).isEqualTo(503);
                    assertThat(missingRowBasic.body()).contains("MAINTENANCE_UNAVAILABLE").doesNotContain("SQL");
                    assertThat(send(formLoginRequest(urlC, "admin-a", "admin-pass")).statusCode()).isEqualTo(200);
                }

                // 8) Fail-closed on pool exhaustion (P45) with bounded timeout (< 4 s).
                new ResourceDatabasePopulator(
                        new FileSystemResource("scripts/telemetry-maintenance-postgresql.sql"))
                        .execute(source);
                try (var jvmPool = new Jvm("POOL", schema, true, false, 1)) {
                    String urlPool = jvmPool.request("info").split("\\|")[0];
                    assertThat(jvmPool.request("hold-pool")).isEqualTo("held");
                    try {
                        long started = System.nanoTime();
                        HttpResponse<String> exhausted = send(basicRequest(urlPool, "alice", "user-pass"));
                        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                        assertThat(exhausted.statusCode()).isEqualTo(503);
                        assertThat(exhausted.body()).contains("MAINTENANCE_UNAVAILABLE").doesNotContain("SQL");
                        assertThat(elapsedMs).isLessThan(4_000L);
                    } finally {
                        jvmPool.request("release-pool");
                    }
                }
            }
        } finally {
            adminRoot.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void disabledMaintenancePassesP38WithoutTableAndEnabledGateWorksWithoutRegistryOnPostgresql() throws Exception {
        String schema = "maint_p38_" + UUID.randomUUID().toString().replace("-", "");
        var adminRoot = new JdbcTemplate(baseSource());
        adminRoot.execute("CREATE SCHEMA " + schema);
        var source = schemaSource(schema);
        var jdbc = new JdbcTemplate(source);
        try {
            // Schema WITHOUT diag_maintenance table!
            new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"))
                    .execute(source);
            createOperationLog(jdbc);

            // 1) maintenance.enabled=false + registry.enabled=true on schema without diag_maintenance (P38)
            try (var jvmOff = new Jvm("P38OFF", schema, false, true, 4)) {
                String[] info = jvmOff.request("info").split("\\|");
                String url = info[0];
                UUID runId = UUID.fromString(info[1]);
                await(() -> jdbc.queryForObject(
                        "SELECT count(*) FROM diag_instance WHERE run_id = ?", Integer.class, runId) == 1);
                String caps = jdbc.queryForObject(
                        "SELECT capabilities FROM diag_instance WHERE run_id = ?", String.class, runId);
                assertThat(caps).contains("INSTANCE_HEARTBEAT").doesNotContain(MaintenanceGateSupport.CAPABILITY);

                assertThat(send(formLoginRequest(url, "alice", "user-pass")).statusCode()).isEqualTo(200);
                assertThat(send(basicRequest(url, "alice", "user-pass")).statusCode()).isEqualTo(200);
                assertThat(Integer.parseInt(jvmOff.request("policy-sql-count"))).isZero();
            }

            // 2) maintenance.enabled=true + registry.enabled=false (17-6A.5: gate independent of registry)
            new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/telemetry-maintenance-postgresql.sql"))
                    .execute(source);
            jdbc.update("UPDATE diag_maintenance SET mode='LOGIN_BLOCKED', version=2, changed_by='admin', reason='Без реестра' WHERE policy_id=1");
            try (var jvmNoReg = new Jvm("NOREG", schema, true, false, 4)) {
                String url = jvmNoReg.request("info").split("\\|")[0];
                HttpResponse<String> blockedForm = send(formLoginRequest(url, "alice", "user-pass"));
                assertThat(blockedForm.statusCode()).isEqualTo(403);
                assertThat(blockedForm.body()).contains("Без реестра");
                HttpResponse<String> blockedBasic = send(basicRequest(url, "alice", "user-pass"));
                assertThat(blockedBasic.statusCode()).isEqualTo(503);
                assertThat(blockedBasic.body()).contains("Без реестра");
                assertThat(send(formLoginRequest(url, "admin-a", "admin-pass")).statusCode()).isEqualTo(200);
            }
        } finally {
            adminRoot.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static void createOperationLog(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE operation_log (
                    id bigserial PRIMARY KEY,
                    event_type varchar(32) NOT NULL,
                    level varchar(16) NOT NULL,
                    started_at timestamptz,
                    duration_ms double precision,
                    trace_id varchar(64),
                    user_id varchar(128),
                    session_id varchar(128),
                    operation varchar(255),
                    entity varchar(255),
                    entity_id varchar(64),
                    sql_count integer,
                    sql_total_ms double precision,
                    n1 boolean,
                    error_message text,
                    payload text,
                    diagnostic_code varchar(128),
                    operation_id varchar(128),
                    occurrence_id varchar(128),
                    occurred_at timestamptz,
                    instance_id varchar(255),
                    run_id varchar(64),
                    build varchar(255),
                    fingerprint_version integer,
                    fingerprint varchar(128),
                    fingerprint_limited boolean,
                    trace_window_id uuid
                )
                """);
    }

    private static HttpRequest formLoginRequest(String base, String username, String password) {
        return HttpRequest.newBuilder(URI.create(base + "/login"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=" + username + "&password=" + password))
                .build();
    }

    private static HttpRequest basicRequest(String base, String username, String password) {
        String token = Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(URI.create(base + "/api/report-jpql/preview"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Basic " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
    }

    private static HttpRequest getRequest(String url, String cookie) {
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET();
        if (cookie != null) builder.header("Cookie", cookie);
        return builder.build();
    }

    private static HttpRequest postEmpty(String url, String cookie) {
        var builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.noBody());
        if (cookie != null) builder.header("Cookie", cookie);
        return builder.build();
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String extractCookie(HttpResponse<?> response) {
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    private static DriverManagerDataSource baseSource() {
        assertThat(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"))
                .as("An isolated PostgreSQL stand must be configured for this test")
                .startsWith("jdbc:postgresql://");
        return new DriverManagerDataSource(
                System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private static DriverManagerDataSource schemaSource(String schema) {
        var ds = baseSource();
        ds.setSchema(schema);
        return ds;
    }

    @FunctionalInterface
    private interface Condition {
        boolean getAsBoolean() throws Exception;
    }

    private static void await(Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition timed out while waiting on child JVMs");
            }
            Thread.sleep(25);
        }
    }

    private final class Jvm implements AutoCloseable {
        final String name;
        final Process process;
        final BufferedWriter commands;
        int sequence;

        Jvm(String name, String schema, boolean maintenanceEnabled, boolean registryEnabled, int poolSize)
                throws Exception {
            this.name = name;
            var argsFile = directory.resolve(name + ".args");
            String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                    .replace('\\', '/');
            Files.writeString(argsFile,
                    "-ea\n-Dfile.encoding=UTF-8\n-cp\n\"" + cp + "\"\n"
                            + Worker.class.getName() + "\n"
                            + schema + "\n\""
                            + directory.toString().replace('\\', '/') + "\"\n"
                            + name + "\n"
                            + maintenanceEnabled + "\n"
                            + registryEnabled + "\n"
                            + poolSize + "\n",
                    StandardCharsets.UTF_8);
            process = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "@" + argsFile)
                    .redirectErrorStream(true)
                    .redirectOutput(directory.resolve(name + ".log").toFile())
                    .start();
            commands = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }

        String request(String command) throws Exception {
            int id = ++sequence;
            commands.write(id + " " + command + "\n");
            commands.flush();
            var reply = directory.resolve(name + "." + id);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(reply)) {
                if (!process.isAlive() || System.nanoTime() > deadline) {
                    String logText = Files.exists(directory.resolve(name + ".log"))
                            ? Files.readString(directory.resolve(name + ".log"), StandardCharsets.UTF_8)
                            : "<no log>";
                    throw new AssertionError("Worker " + name + " failed on '" + command + "':\n" + logText);
                }
                Thread.sleep(20);
            }
            return Files.readString(reply, StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws Exception {
            try {
                if (process.isAlive()) {
                    try {
                        request("release");
                    } catch (Exception ignored) { }
                }
            } finally {
                commands.close();
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    public static final class Worker {
        public static void main(String[] args) throws Exception {
            String schema = args[0];
            String workDir = args[1];
            String name = args[2];
            boolean maintenanceEnabled = Boolean.parseBoolean(args[3]);
            boolean registryEnabled = Boolean.parseBoolean(args[4]);
            int poolSize = Integer.parseInt(args[5]);

            HikariConfig hikari = new HikariConfig();
            hikari.setJdbcUrl(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"));
            hikari.setUsername(System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"));
            hikari.setPassword(System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
            hikari.setSchema(schema);
            hikari.setMaximumPoolSize(poolSize);
            hikari.setMinimumIdle(1);
            hikari.setConnectionTimeout(poolSize == 1 ? 300L : 3000L);
            HikariDataSource pool = new HikariDataSource(hikari);

            AtomicInteger policySqlCount = new AtomicInteger();
            DataSource spySource = new DelegatingDataSource(pool) {
                @Override
                public Connection getConnection() throws SQLException {
                    Connection target = super.getConnection();
                    return (Connection) Proxy.newProxyInstance(
                            Connection.class.getClassLoader(),
                            new Class<?>[] {Connection.class},
                            (proxy, method, callArgs) -> {
                                if ((method.getName().equals("prepareStatement") || method.getName().equals("prepareCall"))
                                        && callArgs != null && callArgs.length > 0 && callArgs[0] instanceof String sql
                                        && sql.toLowerCase().contains("diag_maintenance")) {
                                    policySqlCount.incrementAndGet();
                                }
                                try {
                                    return method.invoke(target, callArgs);
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
                }
            };

            JdbcTemplate jdbc = new JdbcTemplate(spySource);
            DbClock clock = new DbClock(spySource, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
            AsyncEventSink sink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(spySource), 64);
            MaintenancePolicyServiceImpl policyService = new MaintenancePolicyServiceImpl(
                    jdbc, clock, sink, maintenanceEnabled, 2, 500, 5);
            ControllableAdmissionGate controlledGate = new ControllableAdmissionGate(new MaintenanceAdmissionGate() {
                @Override public boolean enabled() { return policyService.enabled(); }
                @Override public Decision check(boolean admin) { return policyService.check(admin); }
            });
            ObjectProvider<MaintenanceAdmissionGate> gateProvider = providerOf(controlledGate);

            var encoder = new BCryptPasswordEncoder();
            var users = new InMemoryUserDetailsManager(
                    User.withUsername("alice").password(encoder.encode("user-pass")).authorities("ROLE_USER").build(),
                    User.withUsername("bob").password(encoder.encode("user-pass")).authorities("ROLE_USER").build(),
                    User.withUsername("admin-a").password(encoder.encode("admin-pass")).authorities("ROLE_ADMIN").build(),
                    User.withUsername("admin-b").password(encoder.encode("admin-pass")).authorities("ROLE_ADMIN").build());

            DaoAuthenticationProvider dao = new DaoAuthenticationProvider(users);
            dao.setPasswordEncoder(encoder);
            dao.setPostAuthenticationChecks(new MaintenancePostAuthenticationChecks(gateProvider, maintenanceEnabled));
            ProviderManager authManager = new ProviderManager(List.of(dao));
            MaintenanceBasicAuthenticationEntryPoint basicEntryPoint = new MaintenanceBasicAuthenticationEntryPoint();

            MaintenanceGateRegistration registration = new MaintenanceGateRegistration(gateProvider, maintenanceEnabled);
            registration.markBasicChainWired();
            registration.markVaadinChainWired();

            TelemetryRunIdentity identity = new TelemetryRunIdentity(name, TelemetryRunIdentity.Kind.DEV, "17-6a-4-5-test");
            RegistryPublication publisher = registryEnabled
                    ? new RegistryPublication(spySource, clock, identity, sink,
                    Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofSeconds(1),
                    2, 500, 5, null, Duration.ofDays(7), new LocalPresenceRegistry(clock))
                    : null;
            if (publisher != null) {
                publisher.setMaintenanceGate(registration::isActive);
            }

            Tomcat tomcat = new Tomcat();
            tomcat.setBaseDir(Path.of(workDir, name + "-tomcat").toString());
            tomcat.setHostname("127.0.0.1");
            tomcat.setPort(0);
            tomcat.getConnector().setProperty("address", "127.0.0.1");
            var ctx = tomcat.addContext("", workDir);
            Tomcat.addServlet(ctx, "maint-probe", new HttpServlet() {
                @Override
                protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    String path = req.getRequestURI();
                    if ("/login".equals(path)) {
                        handleFormLogin(req, resp, authManager);
                    } else if ("/logout".equals(path)) {
                        HttpSession session = req.getSession(false);
                        if (session != null) session.invalidate();
                        resp.setStatus(200);
                        resp.getWriter().write("logged-out");
                    } else if ("/api/report-jpql/preview".equals(path)) {
                        handleBasic(req, resp, authManager, basicEntryPoint);
                    } else {
                        resp.setStatus(404);
                    }
                }

                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    if ("/work".equals(req.getRequestURI())) {
                        HttpSession session = req.getSession(false);
                        if (session == null
                                || session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY) == null
                                || SessionKeys.read(session::getAttribute) == null) {
                            resp.setStatus(401);
                            return;
                        }
                        jdbc.update("UPDATE business_probe SET saved_value = saved_value + 1 WHERE id = 1");
                        resp.setStatus(200);
                        resp.getWriter().write("saved");
                        return;
                    }
                    resp.setStatus(404);
                }
            });
            ctx.addServletMappingDecoded("/*", "maint-probe");

            AtomicReference<Connection> heldPoolConnection = new AtomicReference<>();
            try (var input = new Scanner(System.in, StandardCharsets.UTF_8)) {
                tomcat.start();
                identity.webServerStarted(tomcat.getConnector().getLocalPort());
                if (publisher != null) {
                    publisher.start();
                }
                while (input.hasNextLine()) {
                    String[] parts = input.nextLine().split(" ", 2);
                    String seq = parts[0];
                    String cmd = parts[1];
                    String result = executeCommand(cmd, tomcat, identity, policyService,
                            controlledGate, policySqlCount, pool, heldPoolConnection);
                    Path reply = Path.of(workDir, name + "." + seq);
                    Path pending = reply.resolveSibling(reply.getFileName() + ".pending");
                    Files.writeString(pending, result, StandardCharsets.UTF_8);
                    Files.move(pending, reply);
                }
            } finally {
                controlledGate.release();
                Connection held = heldPoolConnection.getAndSet(null);
                if (held != null) {
                    try { held.close(); } catch (SQLException ignored) { }
                }
                if (publisher != null) {
                    publisher.publishOnShutdown();
                    publisher.destroy();
                }
                tomcat.stop();
                tomcat.destroy();
                sink.close();
                pool.close();
            }
        }

        private static String executeCommand(
                String cmd,
                Tomcat tomcat,
                TelemetryRunIdentity identity,
                MaintenancePolicyService policyService,
                ControllableAdmissionGate gate,
                AtomicInteger policySqlCount,
                HikariDataSource pool,
                AtomicReference<Connection> heldPoolConnection) throws Exception {
            if ("info".equals(cmd)) {
                return "http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "|" + identity.origin().runId();
            }
            if ("policy-sql-count".equals(cmd)) {
                return Integer.toString(policySqlCount.get());
            }
            if ("arm-before-read".equals(cmd)) {
                gate.armBeforeRead();
                return "ok";
            }
            if ("arm-after-read".equals(cmd)) {
                gate.armAfterRead();
                return "ok";
            }
            if ("pause-state".equals(cmd)) {
                return gate.state();
            }
            if ("release".equals(cmd)) {
                gate.release();
                return "ok";
            }
            if ("hold-pool".equals(cmd)) {
                heldPoolConnection.set(pool.getConnection());
                return "held";
            }
            if ("release-pool".equals(cmd)) {
                Connection c = heldPoolConnection.getAndSet(null);
                if (c != null) c.close();
                return "released";
            }
            if (cmd.startsWith("change ")) {
                String[] tokens = cmd.split(" ", 5);
                long expectedVersion = Long.parseLong(tokens[1]);
                Mode mode = Mode.valueOf(tokens[2]);
                String actor = tokens[3];
                String reason = tokens[4];
                SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        actor, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                try {
                    MaintenancePolicy updated = policyService.change(expectedVersion, mode, reason);
                    return "OK|" + updated.version() + "|" + updated.mode().name() + "|" + updated.changedBy();
                } catch (MaintenancePolicyService.VersionConflictException conflict) {
                    return "CONFLICT|" + conflict.expectedVersion() + "|" + conflict.actualVersion();
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }
            throw new IllegalArgumentException("Unknown worker command: " + cmd);
        }

        private static void handleFormLogin(
                HttpServletRequest req,
                HttpServletResponse resp,
                ProviderManager authManager) throws IOException {
            String username = req.getParameter("username");
            String password = req.getParameter("password");
            HttpSession session = req.getSession(true);
            try {
                Authentication auth = authManager.authenticate(
                        UsernamePasswordAuthenticationToken.unauthenticated(username, password));
                SecurityContext sec = SecurityContextHolder.createEmptyContext();
                sec.setAuthentication(auth);
                session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, sec);
                SessionKeys.startInteractiveLogin(session::setAttribute);
                resp.setStatus(200);
                resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
                resp.getWriter().write(SessionKeys.read(session::getAttribute).toString());
            } catch (MaintenanceLoginBlockedException blocked) {
                session.setAttribute(WebAttributes.AUTHENTICATION_EXCEPTION, blocked);
                resp.setStatus(blocked.isPolicyUnavailable() ? 503 : 403);
                resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
                Object ctx = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                UUID key = SessionKeys.read(session::getAttribute);
                resp.getWriter().write((blocked.isPolicyUnavailable() ? "UNAVAILABLE|" : "BLOCKED|")
                        + blocked.userMessage() + "|auth=" + ctx + "|sessionKey=" + key);
            } catch (AuthenticationException failed) {
                session.setAttribute(WebAttributes.AUTHENTICATION_EXCEPTION, failed);
                resp.setStatus(401);
                resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
                resp.getWriter().write("UNAUTHORIZED");
            }
        }

        private static void handleBasic(
                HttpServletRequest req,
                HttpServletResponse resp,
                ProviderManager authManager,
                MaintenanceBasicAuthenticationEntryPoint entryPoint) throws IOException {
            String header = req.getHeader("Authorization");
            if (header == null || !header.startsWith("Basic ")) {
                resp.setStatus(401);
                return;
            }
            String decoded = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
            int sep = decoded.indexOf(':');
            String username = sep < 0 ? decoded : decoded.substring(0, sep);
            String password = sep < 0 ? "" : decoded.substring(sep + 1);
            try {
                Authentication auth = authManager.authenticate(
                        UsernamePasswordAuthenticationToken.unauthenticated(username, password));
                // Emulate REPORTS:JPQL_PREVIEW grant: granted to alice, denied to admin-b (403 after admission).
                if (!"alice".equals(auth.getName())) {
                    resp.setStatus(403);
                    resp.getWriter().write("FORBIDDEN");
                    return;
                }
                resp.setStatus(200);
                resp.getWriter().write("OK");
            } catch (AuthenticationException ex) {
                try {
                    entryPoint.commence(req, resp, ex);
                } catch (Exception inner) {
                    throw new IOException(inner);
                }
            }
        }
    }

    private static final class ControllableAdmissionGate implements MaintenanceAdmissionGate {
        private final MaintenanceAdmissionGate delegate;
        private volatile String armedMode = "NONE";
        private volatile String currentState = "IDLE";
        private volatile CountDownLatch releaseLatch = new CountDownLatch(0);

        ControllableAdmissionGate(MaintenanceAdmissionGate delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean enabled() {
            return delegate.enabled();
        }

        void armBeforeRead() {
            this.releaseLatch = new CountDownLatch(1);
            this.currentState = "ARMED_BEFORE_READ";
            this.armedMode = "BEFORE";
        }

        void armAfterRead() {
            this.releaseLatch = new CountDownLatch(1);
            this.currentState = "ARMED_AFTER_READ";
            this.armedMode = "AFTER";
        }

        void release() {
            this.armedMode = "NONE";
            this.releaseLatch.countDown();
        }

        String state() {
            return currentState;
        }

        @Override
        public Decision check(boolean admin) {
            if (!admin && "BEFORE".equals(armedMode)) {
                armedMode = "NONE";
                currentState = "HELD_BEFORE_READ";
                awaitRelease();
                currentState = "RESUMED_BEFORE_READ";
            }
            Decision decision = delegate.check(admin);
            if (!admin && "AFTER".equals(armedMode)) {
                armedMode = "NONE";
                currentState = "HELD_AFTER_READ";
                awaitRelease();
                currentState = "RESUMED_AFTER_READ";
            }
            return decision;
        }

        private void awaitRelease() {
            try {
                if (!releaseLatch.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Test did not release admission pause");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Admission pause interrupted", interrupted);
            }
        }
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) throws BeansException {
                if (instance == null) throw new IllegalStateException("absent");
                return instance;
            }
            @Override public T getIfAvailable() throws BeansException { return instance; }
            @Override public T getIfUnique() throws BeansException { return instance; }
            @Override public T getObject() throws BeansException { return getObject(new Object[0]); }
            @Override public Stream<T> stream() { return instance == null ? Stream.empty() : Stream.of(instance); }
        };
    }
}
