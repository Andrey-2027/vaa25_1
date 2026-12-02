package org.ipro.telemetry.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.core.Frame;
import org.ipro.telemetry.core.Operation;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.SqlExecutionMonitor;
import org.ipro.telemetry.core.SqlStatementInspector;
import org.ipro.telemetry.core.SqlStatementListener;
import org.ipro.telemetry.core.SqlTimingBridge;
import org.ipro.telemetry.core.TreeJsonRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Real Hibernate executions and database payload, using connection-local tables only. */
class JdbcIntervalsPersistenceIT {
    @Entity(name = "JdbcIntervalProbe") @Table(name = "jdbc_interval_probe")
    public static class Probe {
        @Id public Integer id;
        public String label;
        public Probe() { }
        Probe(int id) { this.id = id; label = "row-" + id; }
    }

    @Test void h2ActualExecutionsAndBatchRoundTrip() {
        verify("jdbc:h2:mem:jdbc_intervals_" + UUID.randomUUID() + ";MODE=PostgreSQL", "sa", "");
    }
    @Test @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlActualExecutionsAndBatchRoundTrip() {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"), System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url, String user, String password) {
        var previousMdc = MDC.getCopyOfContextMap(); var previousContext = SqlTimingBridge.operationContext();
        var source = new SingleConnectionDataSource(url, user, password, true);
        var jdbc = new JdbcTemplate(source);
        try {
            jdbc.execute("create temporary table jdbc_interval_probe (id integer primary key, label varchar(255))");
            jdbc.execute("create temporary table jdbc_interval_payload (payload text)");
            var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                    "hibernate.connection.datasource", source,
                    "hibernate.session.events.auto", SqlStatementListener.class.getName(),
                    "hibernate.session_factory.statement_inspector", new SqlStatementInspector(),
                    "hibernate.jdbc.batch_size", "2",
                    "hibernate.hbm2ddl.auto", "none")).build();
            try (var factory = new MetadataSources(registry).addAnnotatedClass(Probe.class)
                    .buildMetadata().buildSessionFactory()) {
                var context = new OperationContext(new PerfCounterStore(60), () -> "admin", op -> {}, 500);
                SqlTimingBridge.setOperationContext(context);
                MDC.put(org.ipro.telemetry.core.MdcKeys.TRACE, "1");
                var root = (Operation) context.beginFrame("jdbc real");
                try (var session = factory.openSession()) {
                    var tx = session.beginTransaction();
                    var child = context.beginFrame("load");
                    for (int i = 0; i < 3; i++) assertThat(session.createNativeQuery("select 42", Integer.class)
                            .getSingleResult()).isEqualTo(42);
                    finish(context, child);
                    for (int i = 1; i <= 4; i++) session.persist(new Probe(i));
                    session.flush(); tx.commit();
                }
                finish(context, root);
                jdbc.update("insert into jdbc_interval_payload(payload) values (?)", TreeJsonRenderer.render(root, true));
                var saved = OperationDetailsReader.read(jdbc.queryForObject("select payload from jdbc_interval_payload", String.class));
                var child = saved.root().children().getFirst();
                assertThat(child.ownSql().count()).isEqualTo(3);
                assertThat(child.statements()).hasSize(3).allSatisfy(sql -> {
                    assertThat(sql.text()).isEqualTo("select 42"); assertThat(sql.hasInterval()).isTrue();
                    assertThat(sql.templateKey()).isNotBlank();
                });
                assertThat(saved.root().statements()).hasSize(2).allSatisfy(sql -> {
                    assertThat(sql.batch()).isTrue(); assertThat(sql.text()).containsIgnoringCase("insert into jdbc_interval_probe");
                    assertThat(sql.hasInterval()).isTrue();
                    assertThat(sql.templateKey()).isNotBlank();
                });
                String selectKey = child.statements().getFirst().templateKey();
                String batchKey = saved.root().statements().getFirst().templateKey();
                assertThat(child.statements()).extracting(OperationDetails.Statement::templateKey).containsOnly(selectKey);
                assertThat(saved.root().statements()).extracting(OperationDetails.Statement::templateKey).containsOnly(batchKey);
                assertThat(selectKey).isNotEqualTo(batchKey);
                assertThat(saved.root().sql().count()).isEqualTo(5);
                assertThat(saved.sqlCapture().capturedExecutions()).isEqualTo(5);
                assertThat(saved.sqlCapture().partial()).isFalse();
                assertThat(saved.sqlSummary()).isNull();
                assertThat(all(saved.root())).extracting(OperationDetails.Statement::executionId).doesNotHaveDuplicates();
                assertThat(jdbc.queryForObject("select count(*) from jdbc_interval_probe", Integer.class)).isEqualTo(4);

                var failed = (Operation) context.beginFrame("jdbc failure");
                try (var session = factory.openSession()) {
                    var tx = session.beginTransaction();
                    assertThatThrownBy(() -> session.createNativeQuery("select 1 / :divisor", Integer.class)
                            .setParameter("divisor", 0).getResultList()).isInstanceOf(RuntimeException.class);
                    tx.rollback();
                }
                finish(context, failed);
                assertThat(OperationDetailsReader.read(TreeJsonRenderer.render(failed, true)).root().statements())
                        .hasSize(1).allSatisfy(sql -> assertThat(sql.hasInterval()).isTrue());
                var next = (Operation) context.beginFrame("jdbc after failure");
                try (var session = factory.openSession()) {
                    assertThat(session.createNativeQuery("select 43", Integer.class).getSingleResult()).isEqualTo(43);
                }
                finish(context, next);
                assertThat(next.getTraceSqls()).hasSize(1);
                assertThat(next.getTraceSqls().getFirst().sql()).isEqualTo("select 43");

                MDC.remove(org.ipro.telemetry.core.MdcKeys.TRACE);
                var ordinary = (Operation) context.beginFrame("jdbc without trace");
                try (var session = factory.openSession()) {
                    var tx = session.beginTransaction();
                    var load = context.beginFrame("ordinary load");
                    for (int i = 0; i < 3; i++) assertThat(session.createNativeQuery("select 44", Integer.class)
                            .getSingleResult()).isEqualTo(44);
                    finish(context, load);
                    session.persist(new Probe(5));
                    session.persist(new Probe(6));
                    session.flush();
                    tx.commit();
                }
                finish(context, ordinary);
                assertThat(ordinary.isTraceActive()).isFalse();
                assertThat(ordinary.getTraceSqls()).isEmpty();
                assertThat(ordinary.getChildren().getFirst().getTraceSqls()).isEmpty();
                assertThat(ordinary.getChildren().getFirst().getSqlCount()).isEqualTo(3);
                assertThat(ordinary.getSqlCount()).isEqualTo(1);
                assertThat(ordinary.isN1(3)).isTrue();
                assertThat(ordinary.isN1(4)).isFalse();

                jdbc.update("insert into jdbc_interval_payload(payload) values (?)", TreeJsonRenderer.render(ordinary));
                var l1 = OperationDetailsReader.read(jdbc.queryForObject(
                        "select payload from jdbc_interval_payload where payload like '%jdbc without trace%'", String.class));
                assertThat(l1.root().sql().count()).isEqualTo(4);
                assertThat(l1.sqlCapture()).isNull();
                assertThat(l1.sqlSummary().measuredExecutions()).isEqualTo(4);
                assertThat(l1.sqlSummary().partial()).isFalse();
                assertThat(l1.sqlSummary().slowSql()).hasSize(3);
                assertThat(l1.sqlSummary().repeatedSql().count()).isEqualTo(3);
                assertThat(l1.sqlSummary().repeatedSql().example().text()).isEqualTo("select 44");
                assertThat(l1.sqlSummary().repeatedSql().example().spanId()).isEqualTo(l1.root().children().getFirst().spanId());
            } finally { StandardServiceRegistryBuilder.destroy(registry); }
        } finally {
            SqlTimingBridge.setOperationContext(previousContext); source.destroy();
            if (previousMdc == null) MDC.clear(); else MDC.setContextMap(previousMdc);
        }
    }
    private static void finish(OperationContext context, Frame frame) {
        context.endFrame(frame, frame.elapsedNanos(), null);
    }
    private static List<OperationDetails.Statement> all(OperationDetails.Node root) {
        var result = new java.util.ArrayList<>(root.statements());
        root.children().forEach(child -> result.addAll(all(child))); return result;
    }
}
