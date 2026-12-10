package org.ip.views.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.data.provider.DataProvider;
import com.vaadin.flow.data.provider.Query;

import org.ipro.filtergrid.FilterGrid;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistory.Row;
import org.ipro.telemetry.core.FieldAuditQueryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * ДГ2-13.10: screen-level SQL/time/payload measurement for the real HistoryPanel
 * (real FilterGrid/DataProvider -> HistoryGridAdapter -> FieldAuditQueryService -> DB).
 * The corpus has 100 011 rows. SQL is counted on actual JDBC calls; time is measured after
 * warm-up; "bytes" are JSON bytes of Row/Summary DTOs, not the Vaadin UIDL wire format.
 */
class FieldHistoryScreenAcceptanceIT {
    private static final int VOLUME = 100_000;
    private static final int SPECIAL = 11;
    private static final Instant BULK_START = Instant.parse("2026-11-01T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test void h2ScreenBudget() throws Exception {
        verify("jdbc:h2:mem:history_screen_" + UUID.randomUUID()
                + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }

    @Test @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlScreenBudget() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url, String user, String password) throws Exception {
        var oldSecurity = SecurityContextHolder.getContext();
        var oldUi = UI.getCurrent();
        UI.setCurrent(new UI());
        var source = new DriverManagerDataSource(url, user, password);
        var root = new JdbcTemplate(source);
        String schema = "history_screen_" + UUID.randomUUID().toString().replace("-", "");
        root.execute("CREATE SCHEMA " + schema);
        source.setSchema(schema);
        var jdbc = new ProbeJdbc(source);
        try {
            jdbc.execute("CREATE TABLE entity_change_log(id bigint PRIMARY KEY,changed_at timestamp with time zone NOT NULL,"
                    + "change_type varchar(10),entity varchar(200),entity_id varchar(100),user_id varchar(100),trace_id varchar(40),"
                    + "field_count int,record_code varchar(200),record_name varchar(500),payload_version int,"
                    + "operation_id varchar(64),instance_id varchar(256),run_id varchar(256),payload "
                    + (url.startsWith("jdbc:h2:") ? "JSON" : "JSONB") + " NOT NULL)");
            if (url.startsWith("jdbc:h2:")) try (var connection = source.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new FileSystemResource("scripts/telemetry-history-search-h2.sql"));
            }
            fill(jdbc, url);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM entity_change_log", Long.class))
                    .isEqualTo(VOLUME + SPECIAL);

            var admin = SecurityContextHolder.createEmptyContext();
            admin.setAuthentication(new UsernamePasswordAuthenticationToken("admin", "unused",
                    List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(admin);
            var panel = new HistoryPanel(new FieldAuditQueryService(jdbc), new DiagnosticsState(), new HistoryLabels());
            panel.period(null, null);
            var initial = sample(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            assertThat(initial.rows).isEqualTo(50);
            assertThat(initial.total).isEqualTo(VOLUME + SPECIAL);
            var initialWarm = warm(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            report("initial", url, initial, initialWarm);

            panel.adapter().setFilter(new FieldHistory.Filter(null, null, "Bulk", null, null, SetSupport.none(),
                    null, null, null, null, null, null, null));
            var filtered = sample(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            assertThat(filtered.total).isEqualTo(VOLUME);
            assertThat(filtered.rows).isEqualTo(50);
            var filteredWarm = warm(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            report("filter", url, filtered, filteredWarm);

            panel.adapter().resetFilters();
            var next = sample(panel, jdbc, false, new Query<>(50, 50, List.of(), null, null));
            assertThat(next.countSql).isZero();
            assertThat(next.rows).isEqualTo(50);
            var nextWarm = warm(panel, jdbc, false, new Query<>(50, 50, List.of(), null, null));
            report("load-more", url, next, nextWarm);

            panel.adapter().resetFilters();
            var initialAfterReset = sample(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            var resetWarm = warm(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            report("reset", url, initialAfterReset, resetWarm);

            // A rare quick search is a separate, deliberately slow measurement.
            panel.adapter().setQuickSearchTerm("rare-needle");
            var rare = sample(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            assertThat(rare.total).isEqualTo(1);
            assertThat(rare.rows).isEqualTo(1);
            var rareWarm = warm(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            report("quick-text", url, rare, rareWarm);

            // Details are one explicit SELECT; opening the inspector does not fetch the page again.
            panel.adapter().resetFilters();
            var page = sample(panel, jdbc, true, new Query<>(0, 50, List.of(), null, null));
            var selected = page.data.getFirst();
            jdbc.reset();
            long detailsHeapBefore = heapUsed();
            long detailsStart = System.nanoTime();
            panel.openDetails(selected);
            long detailsNanos = System.nanoTime() - detailsStart;
            long detailsHeapAfter = heapUsed();
            assertThat(jdbc.counts).isZero();
            assertThat(jdbc.details).isEqualTo(1);
            assertThat(jdbc.pages).isZero();
            // This extra direct read is outside the measured open-details SQL budget.
            String payload = jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?", String.class, selected.id());
            long payloadBytes = payload == null ? 0 : payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            System.out.printf("FIELD_HISTORY_SCREEN product=%s scenario=details sql=1 detailsMs=%.1f payloadBytes=%d heapBefore=%d heapAfter=%d%n",
                    product(url), detailsNanos / 1_000_000.0, payloadBytes, detailsHeapBefore, detailsHeapAfter);

            var largeFilter = new FieldHistory.Filter(null, null, "Special1", null, null, java.util.Set.of(),
                    null, null, null, null, null, null, null);
            var largeRow = new FieldAuditQueryService(jdbc).fetch(largeFilter,
                    org.springframework.data.domain.PageRequest.of(0, 1)).getFirst();
            jdbc.reset();
            long largeHeapBefore = heapUsed();
            long largeStart = System.nanoTime();
            panel.openDetails(largeRow);
            long largeNanos = System.nanoTime() - largeStart;
            long largeHeapAfter = heapUsed();
            assertThat(jdbc.details).isEqualTo(1);
            assertThat(jdbc.counts).isZero();
            assertThat(jdbc.pages).isZero();
            String largePayload = jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?", String.class, largeRow.id());
            System.out.printf("FIELD_HISTORY_SCREEN product=%s scenario=details-200-rows sql=1 detailsMs=%.1f payloadBytes=%d heapBefore=%d heapAfter=%d%n",
                    product(url), largeNanos / 1_000_000.0, largePayload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, largeHeapBefore, largeHeapAfter);

            System.out.printf("FIELD_HISTORY_SCREEN product=%s events=%d note=warm-median-of-3;"
                            + "bytes=json-row-and-summary-dtos%n", product(url), VOLUME + SPECIAL);
        } finally {
            try {
                jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
            } finally {
                SecurityContextHolder.setContext(oldSecurity);
                UI.setCurrent(oldUi);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Sample sample(HistoryPanel panel, ProbeJdbc jdbc, boolean size, Query<Row, Void> query) throws Exception {
        var provider = (DataProvider<Row, Void>) panel.grid().getDataProvider();
        jdbc.reset();
        long heapBefore = heapUsed();
        long start = System.nanoTime();
        int total = size ? provider.size(query) : -1;
        var data = provider.fetch(query).toList();
        long nanos = System.nanoTime() - start;
        long heapAfter = heapUsed();
        var summaries = new LinkedHashMap<Long, FieldHistory.Summary>();
        for (var row : data) {
            var summary = panel.adapter().summary(row.id());
            if (summary != null) summaries.put(row.id(), summary);
        }
        long rowsBytes = JSON.writeValueAsBytes(data).length;
        long summaryBytes = JSON.writeValueAsBytes(summaries).length;
        System.out.printf("FIELD_HISTORY_SAMPLE nanos=%d heapBefore=%d heapAfter=%d rows=%d%n", nanos, heapBefore, heapAfter, data.size());
        return new Sample(nanos, jdbc.counts, jdbc.pages, jdbc.summaries, total, data.size(),
                summaries.size(), rowsBytes, summaryBytes, data);
    }

    private static Sample warm(HistoryPanel panel, ProbeJdbc jdbc, boolean size, Query<Row, Void> query) throws Exception {
        List<Sample> samples = new ArrayList<>();
        for (int i = 0; i < 3; i++) samples.add(sample(panel, jdbc, size, query));
        samples.sort(java.util.Comparator.comparingLong(Sample::nanos));
        System.out.printf("FIELD_HISTORY_SPREAD minMs=%.3f medianMs=%.3f maxMs=%.3f%n",
                samples.get(0).nanos / 1_000_000.0, samples.get(1).nanos / 1_000_000.0, samples.get(2).nanos / 1_000_000.0);
        return samples.get(1);
    }

    private static void report(String scenario, String url, Sample first, Sample warm) {
        System.out.printf("FIELD_HISTORY_SCREEN product=%s scenario=%s firstMs=%.1f warmMs=%.1f "
                        + "countSql=%d pageSql=%d summarySql=%d sql=%d total=%d rows=%d summaries=%d "
                        + "rowBytes=%d summaryBytes=%d%n",
                product(url), scenario, first.nanos / 1_000_000.0, warm.nanos / 1_000_000.0,
                warm.countSql, warm.pageSql, warm.summarySql,
                warm.countSql + warm.pageSql + warm.summarySql,
                warm.total, warm.rows, warm.summaries, warm.rowBytes, warm.summaryBytes);
    }

    /** Process heap occupancy, without forced GC: includes JDBC/VM allocations, not retained screen size. */
    private static long heapUsed() {
        return java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static String product(String url) {
        return url.startsWith("jdbc:h2:") ? "H2" : "PostgreSQL";
    }

    private static void fill(ProbeJdbc jdbc, String url) {
        String json = url.startsWith("jdbc:h2:") ? "? FORMAT JSON" : "CAST(? AS jsonb)";
        var batch = new ArrayList<Object[]>(1000);
        for (int i = 1; i <= VOLUME; i++) {
            batch.add(new Object[]{(long) i, Timestamp.from(BULK_START.plusSeconds(i)), "UPDATE", "Bulk",
                    Integer.toString(i), "bulk-user", null, 1, "B" + i, "Bulk record " + i, 2, "[]"});
            if (batch.size() == 1000) {
                jdbc.batchUpdate("INSERT INTO entity_change_log(id,changed_at,change_type,entity,entity_id,user_id,"
                        + "trace_id,field_count,record_code,record_name,payload_version,payload) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?," + json + ")", batch);
                batch.clear();
            }
        }
        for (int i = 0; i < SPECIAL; i++) {
            int id = VOLUME + i + 1;
            boolean target = i == 0;
            batch.add(new Object[]{(long) id, Timestamp.from(BULK_START.plusSeconds(i + 1)), "UPDATE",
                    target ? "Document" : "Special" + i, Integer.toString(id), target ? "alice" : "special-user",
                    target ? "HISTORIC-ONLY" : "C-" + id, 1,
                    target ? "HISTORIC-ONLY" : "S-" + id, target ? "Удалённая запись" : "Special " + i, 2,
                    target ? "[{\"field\":\"status\",\"old\":\"rare-needle\",\"new\":\"changed\"}]" : "[]"});
        }
        jdbc.batchUpdate("INSERT INTO entity_change_log(id,changed_at,change_type,entity,entity_id,user_id,"
                + "trace_id,field_count,record_code,record_name,payload_version,payload) "
                + "VALUES(?,?,?,?,?,?,?,?,?,?,?," + json + ")", batch);
        var largeRows = new ArrayList<java.util.Map<String, Object>>();
        for (int i = 1; i <= 200; i++) largeRows.add(java.util.Map.of("id", i, "lineNumber", i,
                "name", "Измерительная строка " + i, "action", "UPDATE", "changes",
                List.of(java.util.Map.of("field", "qt", "old", "1.000", "new", "2.000"))));
        try {
            String largePayload = JSON.writeValueAsString(List.of(java.util.Map.of("field", "PrdSpecMtr",
                    "changed", 200, "added", 0, "removed", 0, "totalRows", 200, "storedRows", 200,
                    "omittedRows", 0, "rows", largeRows)));
            jdbc.update("UPDATE entity_change_log SET payload=" + (url.startsWith("jdbc:h2:") ? "? FORMAT JSON" : "CAST(? AS jsonb)")
                    + " WHERE id=?", largePayload, VOLUME + 2L);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot build measured payload", failure);
        }
    }

    private record Sample(long nanos, int countSql, int pageSql, int summarySql, int total, int rows,
                          int summaries, long rowBytes, long summaryBytes, List<Row> data) { }

    private static final class ProbeJdbc extends JdbcTemplate {
        int counts, pages, summaries, details;
        ProbeJdbc(DriverManagerDataSource source) { super(source); }
        void reset() { counts = pages = summaries = details = 0; }
        @Override public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            counts++;
            return super.queryForObject(sql, type, args);
        }
        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (sql.startsWith("SELECT id,payload_version,payload")) summaries++;
            else if (sql.contains("WHERE l.id=?")) details++;
            else pages++;
            return super.query(sql, mapper, args);
        }
    }

    private static final class SetSupport {
        static java.util.Set<FieldHistory.Action> none() { return java.util.Set.of(); }
    }
}
