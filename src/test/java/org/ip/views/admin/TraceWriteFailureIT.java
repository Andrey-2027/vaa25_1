package org.ip.views.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Span;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.UserContext;
import org.ipro.telemetry.core.AsyncEventSink;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.TraceDumpHandler;
import org.ipro.telemetry.core.TraceRequestFilter;
import org.ipro.telemetry.core.TraceServiceImpl;
import org.ipro.telemetry.model.OperationLogEntity;
import org.ipro.telemetry.model.TraceSettingsEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class TraceWriteFailureIT {
    private static final String USER = "trace-probe-admin";
    private static final String CONSTRAINT = "probe_reject_trace";

    @Test
    void h2ShowsFailedWriteWhileTraceRemainsActive() throws Exception {
        verify("jdbc:h2:mem:trace_write_" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlShowsFailedWriteWhileTraceRemainsActive() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"), System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private static void verify(String url, String username, String password) throws Exception {
        var source = new DriverManagerDataSource(url, username, password);
        var root = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
        String schema = "trace_write_" + UUID.randomUUID().toString().replace("-", "");
        root.execute("CREATE SCHEMA " + schema);
        source.setSchema(schema);
        var jdbc = new JdbcTemplate(source);
        var previousSecurity = SecurityContextHolder.getContext();
        try {
            createTables(source, schema);
            var security = SecurityContextHolder.createEmptyContext();
            security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    USER, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(security);

            var identity = new TelemetryRunIdentity("trace-write-probe", TelemetryRunIdentity.Kind.DEV, "trace-test-build");
            try (var sink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(source), 64)) {
                var trace = new TraceServiceImpl(jdbc, () -> sink, true);
                var journal = new JournalQueryService(jdbc, null, () -> sink, identity);
                var operations = new OperationContext(new PerfCounterStore(60), UserContext.defaultInstance(),
                        new TraceDumpHandler(sink, 5), 64, identity.origin());
                var filter = new TraceRequestFilter(trace);
                trace.startTrace(USER, 5);
                var windows = trace.activeTraces();
                assertThat(windows).extracting(TraceService.TraceWindow::userId).containsExactly(USER);
                var panel = new TracePanel(journal, mock(JournalSearchService.class), trace);

                recordTrace(filter, operations, sink, "probe:before");
                assertThat(savedTraces(jdbc)).containsExactly("probe:before");
                Origin storedOrigin = jdbc.queryForObject("""
                        SELECT instance_id, run_id, build, payload FROM operation_log
                        WHERE event_type = 'TRACE' AND operation = 'probe:before'
                        """, (row, index) -> {
                            var persisted = new Origin(row.getString(1), row.getString(2), row.getString(3));
                            assertThat(OperationDetailsReader.read(row.getString(4)).origin()).isEqualTo(persisted);
                            return persisted;
                        });
                assertThat(storedOrigin).isEqualTo(identity.origin());

                jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT " + CONSTRAINT
                        + " CHECK (event_type <> 'TRACE' OR operation = 'probe:before')");
                try {
                    recordTrace(filter, operations, sink, "probe:rejected");
                    panel.onShow();

                    assertThat(savedTraces(jdbc)).containsExactly("probe:before");
                    assertThat(trace.activeTraces()).isEqualTo(windows);
                    assertThat(journal.sinkHealth().failedBatches()).isEqualTo(1);
                    assertThat(journal.sinkHealth().lastError()).containsIgnoringCase(CONSTRAINT);
                    assertThat(textOf(panel)).anyMatch(text -> text.contains("записано событий 1")
                            && text.contains("сбоев записи 1") && text.contains("Последняя ошибка записи")
                            && text.toLowerCase(java.util.Locale.ROOT).contains(CONSTRAINT));
                    assertThat(textOf(panel)).contains("Окно TRACE для " + USER + " открыто");
                    assertThat(textOf(panel)).anyMatch(text -> text.contains("экземпляр (instanceId) trace-write-probe")
                            && text.contains("запуск (runId) " + identity.origin().runId()));
                } finally {
                    jdbc.execute("ALTER TABLE operation_log DROP CONSTRAINT " + CONSTRAINT);
                }

                recordTrace(filter, operations, sink, "probe:recovered");
                panel.onShow();

                assertThat(savedTraces(jdbc)).containsExactly("probe:before", "probe:recovered");
                assertThat(trace.activeTraces()).isEqualTo(windows);
                assertThat(textOf(panel)).contains("Окно TRACE для " + USER + " открыто");
                assertThat(textOf(panel)).anyMatch(text -> text.contains("записано событий 2")
                        && text.contains("сбоев записи 1"));
            }
        } finally {
            SecurityContextHolder.setContext(previousSecurity);
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static void createTables(DriverManagerDataSource source, String schema) {
        var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                "hibernate.connection.datasource", source,
                "hibernate.default_schema", schema,
                "hibernate.hbm2ddl.auto", "create",
                "hibernate.hbm2ddl.halt_on_error", "true")).build();
        try (var ignored = new MetadataSources(registry)
                .addAnnotatedClass(OperationLogEntity.class).addAnnotatedClass(TraceSettingsEntity.class)
                .buildMetadata().buildSessionFactory()) {
            // Use the same column mappings as the application.
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    private static void recordTrace(TraceRequestFilter filter, OperationContext operations, AsyncEventSink sink,
                                    String name) throws Exception {
        filter.doFilter(new MockHttpServletRequest("GET", "/trace-write-probe"), new MockHttpServletResponse(),
                (request, response) -> {
                    try (var operation = operations.beginOperation(name)) {
                        assertThat(operation.isActive()).isTrue();
                    }
                });
        sink.flush();
    }

    private static List<String> savedTraces(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT operation FROM operation_log WHERE event_type = 'TRACE' ORDER BY id", String.class);
    }

    private static List<String> textOf(Component component) {
        return components(component).filter(Span.class::isInstance).map(Span.class::cast)
                .filter(Span::isVisible).map(Span::getText).toList();
    }

    private static Stream<Component> components(Component component) {
        return Stream.concat(Stream.of(component), component.getChildren().flatMap(TraceWriteFailureIT::components));
    }
}
