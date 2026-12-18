package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.ipro.telemetry.api.SessionTerminationService.RESULT_AUDIT_UNCONFIRMED;
import static org.mockito.Mockito.mock;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.function.DeploymentConfiguration;
import com.vaadin.flow.server.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.*;
import java.util.function.BooleanSupplier;
import org.apache.catalina.startup.Tomcat;
import org.ipro.telemetry.api.RegistryOperations;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.ipro.telemetry.api.SessionTerminationService.Command;
import org.ipro.vaadin.telemetry.VaadinSessionTerminator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.*;

@EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
class SessionClosingProcessesIT {
    @TempDir Path directory;
    private final HttpClient client = HttpClient.newHttpClient();
    @Test void admittedHttpSaveCommitsBeforePhysicalClosureWhileOtherJvmAndLoginRemainUsable() throws Exception {
        try (var auditDb = new FieldAuditTransactionsIT.Fixture(true, System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"))) {
        var source = auditDb.source; var jdbc = auditDb.jdbc; String schema = auditDb.schema;
        try (var ddl = source.getConnection()) {
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-session-commands-postgresql.sql")).populate(ddl);
            jdbc.execute("CREATE TABLE business_probe(id integer PRIMARY KEY,saved_value integer)"); jdbc.update("INSERT INTO business_probe VALUES(1,0)");
            var admin = SecurityContextHolder.createEmptyContext(); admin.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))); SecurityContextHolder.setContext(admin);
            var clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
            var commands = new SessionTerminationServiceImpl(jdbc, clock, true, Duration.ofMinutes(3), Duration.ofSeconds(10), 2, 500, 5, auditDb.sink);
            try (var a = new Jvm("A", schema); var b = new Jvm("B", schema)) {
                var address = a.request("info").split("\\|"); var otherAddress = b.request("info").split("\\|");
                var first = login(address[0]); var second = login(address[0]); var foreign = login(otherAddress[0]);
                await(() -> jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE state='ACTIVE'", Integer.class) == 3);
                var saving = client.sendAsync(request(address[0], "/save", first.cookie), HttpResponse.BodyHandlers.ofString());
                long saveDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!a.request("held").equals("true")) {
                    if (saving.isDone()) throw new AssertionError("Save did not start: " + saving.get().body());
                    if (System.nanoTime() > saveDeadline) throw new AssertionError("Save did not acquire the session lock");
                    Thread.sleep(20);
                }
                var target = new Target(UUID.fromString(address[1]), first.key, "alice");
                jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT reject_session_result CHECK(operation <> 'SessionTermination.RESULT')");
                Command command; var actorSession = UUID.randomUUID();
                try (var bound = SessionKeys.bind(actorSession)) { command = commands.request(UUID.randomUUID(), target, "physical close acceptance"); }
                await(() -> commands.find(command.commandId()).orElseThrow().state() == State.DONE);
                assertThat(commands.find(command.commandId()).orElseThrow().resultMessage()).isEqualTo(RESULT_AUDIT_UNCONFIRMED);
                await(() -> {
                    var evidence = RegistryOperations.readClosure(jdbc.queryForObject("SELECT operation_details FROM diag_session WHERE session_key=?", String.class, first.key));
                    return evidence != null && evidence.delayed() && evidence.state().equals("WAITING_REQUESTS");
                });
                assertThat(jdbc.queryForObject("SELECT state FROM diag_session WHERE session_key=?", String.class, first.key)).isEqualTo("CLOSING");
                long version = jdbc.queryForObject("SELECT snapshot_version FROM diag_instance WHERE run_id=?", Long.class, target.runId());
                await(() -> jdbc.queryForObject("SELECT snapshot_version FROM diag_instance WHERE run_id=?", Long.class, target.runId()) > version);
                assertThat(send(address[0], "/probe", first.cookie).statusCode()).isEqualTo(401);
                assertThat(send(address[0], "/probe", second.cookie).statusCode()).isEqualTo(200);
                assertThat(send(otherAddress[0], "/probe", foreign.cookie).statusCode()).isEqualTo(200);
                assertThat(send(address[0], "/basic", first.cookie).statusCode()).isEqualTo(200);
                a.request("release"); assertThat(saving.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
                await(() -> jdbc.queryForObject("SELECT state FROM diag_session WHERE session_key=?", String.class, first.key).equals("ENDED"));
                assertThat(jdbc.queryForObject("SELECT saved_value FROM business_probe WHERE id=1", Integer.class)).isEqualTo(1);
                assertThat(a.request("destroyed")).isEqualTo("1");
                assertThat(commands.find(command.commandId()).orElseThrow().resultMessage()).isEqualTo(RESULT_AUDIT_UNCONFIRMED);
                assertThat(jdbc.queryForObject("SELECT write_errors FROM diag_instance WHERE run_id=?", Long.class, target.runId())).isPositive();
                jdbc.execute("ALTER TABLE operation_log DROP CONSTRAINT reject_session_result");
                await(() -> commands.find(command.commandId()).orElseThrow().resultMessage() == null);
                var audits = jdbc.queryForList("SELECT operation,user_id,session_id,run_id,payload FROM operation_log WHERE trace_id=? ORDER BY id", command.commandId().toString());
                assertThat(audits).hasSize(2); assertThat(audits).allSatisfy(event -> {
                    assertThat(event.get("user_id")).isEqualTo("operator"); assertThat(event.get("session_id")).isEqualTo(first.key.toString());
                    assertThat(event.get("payload").toString()).contains(actorSession.toString(), target.runId().toString(), "physical close acceptance");
                });
                var resultAudit = audits.stream().filter(event -> event.get("operation").equals("SessionTermination.RESULT")).findFirst().orElseThrow();
                assertThat(resultAudit.get("run_id").toString()).isEqualTo(target.runId().toString());
                assertThat(send(address[0], "/probe", first.cookie).statusCode()).isEqualTo(401);
                assertThat(send(address[0], "/probe", second.cookie).statusCode()).isEqualTo(200);
                var fresh = login(address[0]); assertThat(fresh.key).isNotEqualTo(first.key);
                assertThat(send(address[0], "/probe", fresh.cookie).statusCode()).isEqualTo(200);
                assertThat(commands.find(command.commandId()).orElseThrow().resultCode()).isEqualTo("REVOKED");
                System.out.println("Physical session close: HTTP save committed, one Vaadin destroy, exact login ENDED; JVMs " + address[1] + " / " + otherAddress[1]);
            }
        } finally { SecurityContextHolder.clearContext(); }
        }
    }
    private record Login(UUID key, String cookie) { }
    private Login login(String base) throws Exception { var result = send(base, "/login", null); assertThat(result.statusCode()).isEqualTo(200); return new Login(UUID.fromString(result.body()), result.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0]); }
    private HttpRequest request(String base, String path, String cookie) { var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20)); if (cookie != null) request.header("Cookie", cookie); return request.build(); }
    private HttpResponse<String> send(String base, String path, String cookie) throws Exception { return client.send(request(base, path, cookie), HttpResponse.BodyHandlers.ofString()); }
    private static DriverManagerDataSource source() { return new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"), System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")); }
    private static void await(BooleanSupplier condition) throws Exception { long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12); while (!condition.getAsBoolean()) { if (System.nanoTime() > deadline) throw new AssertionError("Physical close condition timed out"); Thread.sleep(25); } }
    private final class Jvm implements AutoCloseable {
        final String name; final Process process; final BufferedWriter commands; int sequence;
        Jvm(String name, String schema) throws Exception {
            this.name = name; var args = directory.resolve(name + ".args");
            String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")).replace('\\', '/');
            String agent = Path.of(org.mockito.Mockito.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString().replace('\\', '/');
            Files.writeString(args, "-ea\n-Dfile.encoding=UTF-8\n\"-javaagent:" + agent + "\"\n-cp\n\"" + cp + "\"\n" + Worker.class.getName() + "\n" + schema + "\n\"" + directory.toString().replace('\\', '/') + "\"\n" + name + "\n");
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args).redirectErrorStream(true).redirectOutput(directory.resolve(name + ".log").toFile()).start();
            commands = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }
        String request(String command) throws Exception { int id = ++sequence; commands.write(id + " " + command + "\n"); commands.flush(); var reply = directory.resolve(name + "." + id); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15); while (!Files.exists(reply)) { if (!process.isAlive() || System.nanoTime() > deadline) throw new AssertionError(Files.readString(directory.resolve(name + ".log"))); Thread.sleep(20); } return Files.readString(reply); }
        public void close() throws Exception { try { request("release"); } finally { commands.close(); if (!process.waitFor(10, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); } } }
    }
    public static final class Worker {
        public static void main(String[] args) throws Exception {
            var source = source(); source.setSchema(args[0]); var jdbc = new JdbcTemplate(source);
            var clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
            var presence = new LocalPresenceRegistry(clock); var targets = new HttpSessionTargets();
            var identity = new TelemetryRunIdentity(args[2], TelemetryRunIdentity.Kind.DEV, "physical-close-test");
            var auditSink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(source), 64);
            var commands = new SessionCommandExecutor(source, clock, presence, identity, Duration.ofMillis(100), 32, 256, 2, 500, 5, auditSink);
            var closer = new SessionClosingService(presence, new VaadinSessionTerminator(targets, presence, identity), identity, Duration.ofMillis(50), Duration.ofMillis(200), 32, 256);
            var publisher = new RegistryPublication(source, clock, identity, auditSink, Duration.ofMillis(100), Duration.ofSeconds(3), Duration.ofSeconds(1), 2, 500, 5, null, Duration.ofDays(7), presence); publisher.setSessionCommands(commands);
            var held = new CountDownLatch(1); var release = new CountDownLatch(1); var destroyed = new AtomicInteger();
            var tomcat = new Tomcat(); tomcat.setBaseDir(Path.of(args[1], args[2] + "-tomcat").toString()); tomcat.setHostname("127.0.0.1"); tomcat.setPort(0); tomcat.getConnector().setProperty("address", "127.0.0.1");
            var context = tomcat.addContext("", args[1]);
            ((org.apache.catalina.core.StandardContext) context).addApplicationEventListener(new HttpSessionPresenceListener(presence, targets));
            var service = new TestService(); var gate = new SessionRevocationFilter(presence);
            Tomcat.addServlet(context, "probe", new HttpServlet() { @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
                try {
                    var session = request.getSession(false); var auth = SecurityContextHolder.createEmptyContext();
                    if (session != null) { var saved = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY); if (saved instanceof org.springframework.security.core.context.SecurityContext value) auth = value; }
                    if (request.getRequestURI().equals("/login") || request.getRequestURI().equals("/basic")) { auth = SecurityContextHolder.createEmptyContext(); auth.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of())); }
                    SecurityContextHolder.setContext(auth);
                    if (auth.getAuthentication() == null) { response.setStatus(401); return; }
                    gate.doFilter(request, response, (incoming, outgoing) -> {
                        if (request.getRequestURI().equals("/login")) {
                            var http = request.getSession(); http.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, SecurityContextHolder.getContext()); SessionKeys.startInteractiveLogin(http::setAttribute);
                            var lock = new ReentrantLock(); http.setAttribute("testLock", lock); lock.lock();
                            var vaadin = new VaadinSession(service); vaadin.refreshTransients(new WrappedHttpSession(http), service);
                            http.setAttribute(VaadinSession.class.getName() + ".test", vaadin);
                            try { vaadin.addSessionDestroyListener(event -> destroyed.incrementAndGet()); var ui = new UI() { @Override public int getUIId() { return 1; } }; ui.getInternals().setSession(vaadin); vaadin.addUI(ui); } finally { vaadin.unlock(); }
                            response.getWriter().write(SessionKeys.read(http::getAttribute).toString());
                        } else if (request.getRequestURI().equals("/save")) {
                            var vaadin = VaadinSession.getAllSessions(request.getSession()).iterator().next(); vaadin.lock();
                            try { new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> { jdbc.update("UPDATE business_probe SET saved_value=1 WHERE id=1"); held.countDown(); try { if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("save release timeout"); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); } }); response.getWriter().write("saved"); }
                            finally { vaadin.unlock(); }
                        } else response.getWriter().write("ok");
                    });
                } catch (jakarta.servlet.ServletException error) { throw new IOException(error); }
                finally { SecurityContextHolder.clearContext(); RequestContextHolder.resetRequestAttributes(); }
            }}); context.addServletMappingDecoded("/*", "probe");
            try (var input = new Scanner(System.in, StandardCharsets.UTF_8)) {
                tomcat.start(); identity.webServerStarted(tomcat.getConnector().getLocalPort()); commands.start(); closer.start(); publisher.start();
                while (input.hasNextLine()) { var command = input.nextLine().split(" ", 2); String result = switch (command[1]) { case "info" -> "http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "|" + identity.origin().runId(); case "held" -> Boolean.toString(held.getCount() == 0); case "release" -> { release.countDown(); yield "ok"; } case "destroyed" -> Integer.toString(destroyed.get()); default -> throw new IllegalArgumentException(command[1]); }; var reply = Path.of(args[1], args[2] + "." + command[0]); var pending = reply.resolveSibling(reply.getFileName() + ".pending"); Files.writeString(pending, result); Files.move(pending, reply); }
            } finally { release.countDown(); commands.destroy(); closer.destroy(); publisher.publishOnShutdown(); publisher.destroy(); tomcat.stop(); tomcat.destroy(); auditSink.close(); }
        }
    }
    private static final class TestService extends VaadinServletService {
        TestService() { super(new VaadinServlet() { @Override public jakarta.servlet.ServletContext getServletContext() { return new MockServletContext(); } }, mock(DeploymentConfiguration.class)); }
        @Override protected Lock getSessionLock(WrappedSession wrapped) { return (Lock) wrapped.getAttribute("testLock"); }
    }
}
