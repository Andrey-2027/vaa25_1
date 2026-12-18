package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.ipro.telemetry.api.RegistryHealth;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TraceLimits;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.UserContext;
import org.ipro.telemetry.core.AsyncEventSink;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.HttpSessionPresenceListener;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.TelemetryGuard;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.TraceDumpHandler;
import org.ipro.telemetry.core.TraceRequestFilter;
import org.ipro.telemetry.model.OperationLogEntity;
import org.ipro.telemetry.model.TraceSettingsEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** P38: real pre-17.5 schemas, configured services, HTTP capture and the actual JDBC writer. */
class TraceCompatibilityIT {
    private static final String USER = "Админ🧪";
    private org.springframework.security.core.context.SecurityContext previousSecurity;
    private Map<String, String> previousMdc;
    private boolean previousEnabled;

    enum Profile {
        LOCAL(false, false), REGISTRY_LOCAL(true, false), REGISTRY_SYNC(true, true), REGISTRY_ADDRESSED(true,true,true);
        final boolean registry, sync, addressed;
        Profile(boolean registry, boolean sync) { this(registry,sync,false); }
        Profile(boolean registry, boolean sync, boolean addressed) { this.registry = registry; this.sync = sync; this.addressed=addressed; }
    }

    @BeforeEach void authenticate() {
        previousSecurity = SecurityContextHolder.getContext();
        previousMdc = MDC.getCopyOfContextMap(); previousEnabled = TelemetryGuard.isEnabled();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(USER, null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context); TelemetryGuard.setEnabled(true);
    }

    @AfterEach void restore() {
        SecurityContextHolder.setContext(previousSecurity); TelemetryGuard.setEnabled(previousEnabled);
        if (previousMdc == null) MDC.clear(); else MDC.setContextMap(previousMdc);
    }

    @ParameterizedTest @EnumSource(Profile.class)
    void h2OldProfiles(Profile profile) throws Exception {
        verify(new DriverManagerDataSource("jdbc:h2:mem:trace_compat_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""), profile);
    }

    @ParameterizedTest @EnumSource(Profile.class)
    @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL", matches="jdbc:postgresql://.*")
    void postgresqlOldProfiles(Profile profile) throws Exception {
        verify(new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"), System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD")), profile);
    }

    private void verify(DriverManagerDataSource database, Profile profile) throws Exception {
        String schema = "trace_compat_" + UUID.randomUUID().toString().replace("-", "");
        var control = new JdbcTemplate(database); control.execute("CREATE SCHEMA " + schema);
        database.setSchema(schema);
        RegistryPublication publisher = null;
        // H2 CHECK IN caches its creating session; retain the DDL connection as the pooled profiles do.
        try (var ddl = database.getConnection()) {
            mappedSchema(database, "create", false);
            if (profile.registry) new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql")).populate(ddl);
            mappedSchema(database, "validate", profile.registry);
            assertThat(columns(control, schema, "trace_settings"))
                    .doesNotContain("scope_type", "scope_key", "window_id", "run_id", "session_key");
            assertThat(columns(control, schema, "operation_log")).doesNotContain("trace_window_id");
            assertThat(columns(control, schema, "diag_session"))
                    .doesNotContain("applied_trace_window_id", "applied_trace_until", "trace_applied_at");
            if(profile.addressed) new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/telemetry-trace-windows-prepare-"+(database.getUrl().startsWith("jdbc:h2:")?"h2":"postgresql")+".sql"),
                    new FileSystemResource("scripts/telemetry-trace-windows-finalize-"+(database.getUrl().startsWith("jdbc:h2:")?"h2":"postgresql")+".sql"),
                    new FileSystemResource("scripts/telemetry-trace-application-"+(database.getUrl().startsWith("jdbc:h2:")?"h2":"postgresql")+".sql")).populate(ddl);
            assertThat(columns(control,schema,"diag_command")).isEmpty();

            var observed = new ObservedSource(database); var jdbc = new JdbcTemplate(observed);
            var clock = new DbClock(observed, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
            var configuration = new TelemetryAutoConfiguration(new TelemetryProperties());
            var presence = profile.registry ? new LocalPresenceRegistry(clock) : null;
            var beans = new StaticListableBeanFactory();
            var request = login(presence);
            if (presence != null) beans.addBean("presence", presence);
            try (var sink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(observed), 64)) {
                var trace = configuration.configuredTraceService(jdbc, sink, clock, profile.registry, profile.sync,
                        profile.addressed, "3s", beans.getBeanProvider(LocalPresenceRegistry.class));
                trace.loadFromDatabase(null);
                assertThat(trace.addressedTracingEnabled()).isEqualTo(profile.addressed);
                int queriesBefore = observed.sql.size();
                assertThat(trace.requestedWindows()).isEmpty();
                if(profile.addressed) queriesBefore=observed.sql.size();
                if(!profile.addressed) assertThatThrownBy(() -> trace.changeWindow(TraceService.Scope.user(USER), null, 2, "P38"))
                        .isInstanceOf(UnsupportedOperationException.class);
                assertThat(observed.sql).hasSize(queriesBefore);
                var disabled=configuration.sessionTerminationService(jdbc,clock,sink,profile.registry,false,"3m","60s",2,250,5);
                assertThat(disabled.enabled()).isFalse();
                assertThatThrownBy(()->disabled.request(UUID.randomUUID(),new org.ipro.telemetry.api.SessionTerminationService.Target(UUID.randomUUID(),UUID.randomUUID(),USER),"P38"))
                        .isInstanceOf(UnsupportedOperationException.class);
                assertThatThrownBy(()->disabled.find(UUID.randomUUID())).isInstanceOf(UnsupportedOperationException.class);
                assertThatThrownBy(()->disabled.inspect(UUID.randomUUID())).isInstanceOf(UnsupportedOperationException.class);
                assertThat(observed.sql).hasSize(queriesBefore);

                var identity = new TelemetryRunIdentity("compatibility", TelemetryRunIdentity.Kind.DEV, "17.5.6");
                if (profile.registry) {
                    publisher = configuration.registryPublication(jdbc, clock, identity, sink, trace, presence,
                            "100ms", "3s", "1s", 2, 250, 5, "7d");
                    publisher.start();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (publisher.health().state() != RegistryHealth.State.ONLINE && System.nanoTime() < deadline)
                        Thread.sleep(25);
                    assertThat(publisher.health().state()).as(publisher.health().toString()).isEqualTo(RegistryHealth.State.ONLINE);
                }
                var reader = configuration.registryReader(jdbc, clock, profile.registry, "12h", 100, 2, 250, 5, profile.addressed);
                queriesBefore = observed.sql.size();
                var snapshot = reader.read(RegistryReader.Request.current());
                if (profile.registry) {
                    assertThat(snapshot.availability()).isEqualTo(RegistryReader.Availability.AVAILABLE);
                    assertThat(snapshot.instances()).allSatisfy(instance->assertThat(instance.capabilities()).doesNotContain("SESSION_TERMINATION"));
                    assertThat(snapshot.sessions()).hasSize(1).allSatisfy(session -> {
                        assertThat(session.appliedTraceWindowId()).isNull();
                        assertThat(session.appliedTraceUntil()).isNull();
                        assertThat(session.traceAppliedAt()).isNull();
                    });
                } else {
                    assertThat(snapshot.availability()).isEqualTo(RegistryReader.Availability.DISABLED);
                    assertThat(observed.sql).hasSize(queriesBefore);
                    assertThat(columns(control, schema, "diag_instance")).isEmpty();
                    assertThat(columns(control, schema, "diag_session")).isEmpty();
                }

                trace.startTrace(USER, 2); trace.startTraceForAll(3);
                assertThat(trace.activeTraces()).extracting(TraceService.TraceWindow::userId)
                        .containsExactlyInAnyOrder(USER, TraceService.ALL_USERS);
                assertThat(trace.isTraceActive("другой вход")).isTrue();
                var operations = new OperationContext(identity, new PerfCounterStore(60), UserContext.defaultInstance(),
                        new TraceDumpHandler(sink, 5), 64, TraceLimits.DEFAULT, true, presence, trace);
                new TraceRequestFilter(trace).doFilter(request, new MockHttpServletResponse(),
                        (incoming, response) -> { try (var operation = operations.beginOperation("Совместимость.old")) { } });
                sink.flush();
                assertThat(sink.getState().failedBatches()).isZero();
                assertThat(sink.getState().dropped()).isZero();
                long id = jdbc.queryForObject("SELECT id FROM operation_log WHERE event_type='TRACE'", Long.class);
                var journal = new JournalQueryService(jdbc);
                String json = journal.exportTrace(id, true);
                assertThat(json).contains("Совместимость.old");
                if(!profile.addressed) assertThat(json).doesNotContain("traceWindowId");
                assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).path("user").asText()).isEqualTo(USER);
                assertThat(journal.exportTrace(id, false)).contains("Совместимость.old");
                assertThat(jdbc.queryForObject("SELECT user_id FROM operation_log WHERE id=?", String.class, id)).isEqualTo(USER);
                assertThat(jdbc.queryForObject("SELECT session_id FROM operation_log WHERE id=?", String.class, id))
                        .isEqualTo(SessionKeys.read(request.getSession()::getAttribute).toString());

                trace.stopTrace(USER); assertThat(trace.isTraceActive(USER)).isTrue(); // ALL remains.
                trace.stopAllTraces(); assertThat(trace.activeTraces()).isEmpty();
                assertThat(control.queryForObject("SELECT count(*) FROM trace_settings", Integer.class)).isZero();
                // Inspect every prepared/executed statement, including asynchronous publication and writing.
                assertThat(observed.sql).isNotEmpty().allSatisfy(sql -> {
                    assertThat(sql.toLowerCase(java.util.Locale.ROOT)).doesNotContain("diag_command", "diag_maintenance", "diag_policy");
                    if(!profile.addressed) assertThat(sql.toLowerCase(java.util.Locale.ROOT)).doesNotContain("scope_key", "scope_type", "window_id", "trace_window_id", "applied_trace", "trace_applied_at");
                });
                if (!profile.registry) assertThat(observed.sql).noneMatch(sql -> sql.contains("diag_"));
                if (publisher != null) { publisher.publishOnShutdown(); publisher.destroy(); publisher = null; }
            }
        } finally {
            if (publisher != null) publisher.destroy();
            control.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static List<String> columns(JdbcTemplate jdbc, String schema, String table) {
        return jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema=? AND table_name=?",
                String.class, schema, table);
    }

    private static MockHttpServletRequest login(LocalPresenceRegistry presence) {
        var request = new MockHttpServletRequest(); var session = request.getSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, SecurityContextHolder.getContext());
        var previousRequest = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            SessionKeys.startInteractiveLogin((name, value) -> {
                session.setAttribute(name, value);
                if (presence != null) new HttpSessionPresenceListener(presence)
                        .attributeAdded(new jakarta.servlet.http.HttpSessionBindingEvent(session, name, value));
            });
            return request;
        } finally { RequestContextHolder.setRequestAttributes(previousRequest); }
    }

    private static void mappedSchema(DataSource source, String action, boolean registryEntities) throws Exception {
        var services = new StandardServiceRegistryBuilder().applySettings(Map.of("hibernate.connection.datasource", source,
                "hibernate.hbm2ddl.auto", action, "hibernate.hbm2ddl.halt_on_error", "true")).build();
        try {
            var metadata = new MetadataSources(services).addAnnotatedClass(OperationLogEntity.class).addAnnotatedClass(TraceSettingsEntity.class);
            if (registryEntities) {
                metadata.addAnnotatedClass(Class.forName("org.ipro.telemetry.model.DiagnosticInstanceEntity"));
                metadata.addAnnotatedClass(Class.forName("org.ipro.telemetry.model.DiagnosticSessionEntity"));
            }
            try (var factory = metadata.buildMetadata().buildSessionFactory()) { }
        } finally { org.hibernate.boot.registry.StandardServiceRegistryBuilder.destroy(services); }
    }

    private static final class ObservedSource extends DelegatingDataSource {
        final List<String> sql = new CopyOnWriteArrayList<>();
        ObservedSource(DataSource source) { super(source); }
        @Override public Connection getConnection() throws SQLException { return observe(super.getConnection()); }
        @Override public Connection getConnection(String user, String password) throws SQLException {
            return observe(super.getConnection(user, password));
        }
        private Connection observe(Connection connection) {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                try {
                    if (method.getName().startsWith("prepare") && args != null && args[0] instanceof String text) sql.add(text);
                    Object result = method.invoke(connection, args);
                    if (method.getName().equals("createStatement") && result instanceof Statement statement) {
                        return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Statement.class}, (p, m, a) -> {
                            try {
                                if (m.getName().startsWith("execute") && a != null && a[0] instanceof String text) sql.add(text);
                                return m.invoke(statement, a);
                            } catch (InvocationTargetException failure) { throw failure.getCause(); }
                        });
                    }
                    return result;
                } catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
        }
    }
}
