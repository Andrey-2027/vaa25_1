package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.ip.model.AttributeType;
import org.ip.model.AttributeValue;
import org.ip.model.Branch;
import org.ip.model.GroupNom;
import org.ip.model.Journal;
import org.ip.model.Nomenclature;
import org.ip.model.NomAttributeValue;
import org.ip.model.Oper;
import org.ip.model.PrdSpec;
import org.ip.model.PrdSpecMtr;
import org.ip.model.PrdSpecOper;
import org.ip.model.UnitOfMeasurement;
import org.ip.model.Workshop;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.OperationJournal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * ДГ2-13.10: real Hibernate business save inside a real operation, then the same event through
 * search, batch summary, details, record lane and operation journal. Fixed mask/limit/legacy/corrupt
 * examples are inserted separately and labelled by provenance; they are not presented as saves.
 */
class FieldHistoryEndToEndAcceptanceIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Class<?>[] MODEL = {PrdSpec.class, PrdSpecMtr.class, PrdSpecOper.class,
            Journal.class, Nomenclature.class, NomAttributeValue.class, AttributeType.class,
            AttributeValue.class, UnitOfMeasurement.class, GroupNom.class, Oper.class, Workshop.class, Branch.class};
    private static final Instant FIXTURE_TIME = Instant.parse("2026-12-05T09:00:00Z");

    @Test void h2RealSaveAndReadPath() throws Exception {
        verify("jdbc:h2:mem:history_e2e_" + UUID.randomUUID()
                + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }

    @Test @EnabledIfEnvironmentVariable(named = "DIAGNOSTICS_TEST_DATABASE_URL", matches = "jdbc:postgresql://.*")
    void postgresqlRealSaveAndReadPath() throws Exception {
        verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),
                System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }

    private void verify(String url, String user, String password) throws Exception {
        var previousSecurity = SecurityContextHolder.getContext();
        try (var f = new FieldAuditTransactionsIT.Fixture(true, url, user, password, MODEL)) {
            if (url.startsWith("jdbc:h2:")) try (var connection = f.source.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new FileSystemResource("scripts/telemetry-history-search-h2.sql"));
            }
            var admin = SecurityContextHolder.createEmptyContext();
            admin.setAuthentication(new UsernamePasswordAuthenticationToken("admin", "unused",
                    List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(admin);

            FieldAuditBridge.configure(Set.of(), Set.of());
            var seed = f.tx.execute(session -> {
                var unit = new UnitOfMeasurement("pcs", "Pieces", "P");
                f.em.persist(unit);
                var journal = new Journal();
                journal.setCode("E2E-J");
                journal.setName("E2E Journal");
                f.em.persist(journal);
                var nomenclature = new Nomenclature("E2E-NOM", "E2E specification", unit);
                f.em.persist(nomenclature);
                var empty=new PrdSpec();empty.setCodeSpec("NO-CAPTURE");empty.setJournal(journal);empty.setNomenclature(nomenclature);
                f.em.persist(empty);
                return new Seed(journal.getId(), nomenclature.getId(),empty.getId());
            });
            FieldAuditBridge.configure(Set.of("PrdSpec"), Set.of("comment", "route"));

            var correlation = new AtomicReference<FieldAuditCorrelation>();
            long[] specificationId = {0};
            f.tx.executeWithoutResult(status -> {
                try (var operation = f.operations.beginOperation("history:real-save")) {
                    correlation.set(FieldAuditCorrelation.of(f.operations.currentOperation()));
                    var nomenclature = f.em.find(Nomenclature.class, seed.nomenclature());
                    var journal = f.em.find(Journal.class, seed.journal());
                    var specification = new PrdSpec();
                    specification.setCodeSpec("E2E-1");
                    specification.setNomenclature(nomenclature);
                    specification.setJournal(journal);
                    specification.setComment("DO-NOT-STORE-COMMENT");
                    f.em.persist(specification);
                    var material = new PrdSpecMtr();
                    material.setPrdSpec(specification);
                    material.setTypeMtr(1);
                    material.setLineNumber(1);
                    material.setNomenclature(nomenclature);
                    material.setQt(new BigDecimal("1.000"));
                    f.em.persist(material);
                    var route = new PrdSpecOper();
                    route.setPrdSpec(specification);
                    route.setOrder(1);
                    route.setRoute("DO-NOT-STORE-ROUTE");
                    f.em.persist(route);
                    f.em.flush();
                    specificationId[0] = specification.getId();
                }
            });
            f.sink.flush();
            assertThat(f.sink.getState().failedBatches()).isZero();

            var stored = f.jdbc.queryForMap("SELECT id,changed_at,change_type,entity,entity_id,record_code,"
                    + "record_name,payload_version,operation_id,instance_id,run_id FROM entity_change_log "
                    + "WHERE entity='PrdSpec' AND entity_id=?", String.valueOf(specificationId[0]));
            long eventId = ((Number) stored.get("id")).longValue();
            String savedPayload = f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE id=?",
                    String.class, eventId);
            assertThat(stored.get("record_code")).isEqualTo("E2E-1");
            assertThat(stored.get("record_name")).isEqualTo("E2E specification");
            assertThat(stored.get("payload_version")).isEqualTo(2);
            assertThat(stored.get("operation_id")).isEqualTo(correlation.get().operationId());
            assertThat(stored.get("instance_id")).isEqualTo(correlation.get().instanceId());
            assertThat(stored.get("run_id")).isEqualTo(correlation.get().runId());
            var tree = JSON.readTree(savedPayload);
            assertThat(names(tree)).contains("PrdSpecMtr", "PrdSpecOper");
            assertThat(savedPayload).doesNotContain("DO-NOT-STORE");
            assertThat(field(tree, "comment").path("newValue").path("kind").asText()).isEqualTo("MASKED");
            assertThat(field(tree, "PrdSpecOper").path("rows")).hasSize(1);

            var service = new FieldAuditQueryService(f.jdbc);
            var byRecord = new FieldHistory.Filter(null, null, "PrdSpec", String.valueOf(specificationId[0]),
                    null, Set.of(), "E2E-1", "E2E specification", null, null, null, null, null);
            var page = service.search(byRecord, PageRequest.of(0, 20));
            assertThat(page.getTotalElements()).isEqualTo(1);
            assertThat(page.getContent()).extracting(FieldHistory.Row::id).containsExactly(eventId);
            assertThat(service.count(byRecord)).isEqualTo(1);
            assertThat(service.fetch(byRecord, PageRequest.of(0, 20)))
                    .extracting(FieldHistory.Row::id).containsExactly(eventId);
            var extent = service.range("PrdSpec", String.valueOf(specificationId[0])).orElseThrow();
            assertThat(extent.total()).isEqualTo(1);
            assertThat(extent.first()).isEqualTo(extent.last());
            var position = service.locate(byRecord, Sort.unsorted(), eventId, 0).orElseThrow();
            assertThat(position.index()).isZero();
            assertThat(position.total()).isEqualTo(1);
            assertThat(service.options(FieldHistory.Option.ENTITY, "Prd", Set.of(), 0, 20))
                    .contains("PrdSpec");

            var summary = service.summaries(List.of(eventId)).get(eventId);
            assertThat(summary.state()).isEqualTo(FieldHistory.SummaryState.READABLE);
            assertThat(summary.sections()).extracting(FieldHistory.SectionSummary::path)
                    .contains("PrdSpecMtr", "PrdSpecOper");
            assertThat(summary.toString()).doesNotContain("DO-NOT-STORE", "E2E specification");

            var details = service.details(eventId).orElseThrow();
            assertThat(details.row().id()).isEqualTo(eventId);
            assertThat(details.row().operationId()).isEqualTo(correlation.get().operationId());
            assertThat(JSON.readTree(details.payload())).isEqualTo(tree);
            assertThat(details.payload()).isEqualTo(savedPayload);
            assertThat(details.payload()).doesNotContain("DO-NOT-STORE");

            // Record lane: the saved extent and the same record filter return the same event.
            var lane = service.search(new FieldHistory.Filter(null, null, "PrdSpec",
                    String.valueOf(specificationId[0]), null, Set.of(), null, null, null, null, null, null, null),
                    PageRequest.of(0, 20));
            assertThat(lane.getContent()).extracting(FieldHistory.Row::id).containsExactly(eventId);
            assertThat(lane.getTotalElements()).isEqualTo(1);

            // Operation navigation uses the saved key, not a guessed first trace result.
            var operations = new OperationJournalService(f.jdbc);
            var operationFilter = new OperationJournal.Filter(null, null, OperationJournal.Mode.ALL,
                    null, null, null, null, null, null, null, false, correlation.get().operationId(), null);
            var operationPage = operations.search(operationFilter, PageRequest.of(0, 20));
            assertThat(operationPage.getTotalElements()).isEqualTo(1);
            var operationRow = operationPage.getContent().getFirst();
            assertThat(operationRow.key().operationId()).isEqualTo(correlation.get().operationId());
            assertThat(operationRow.key().instanceId()).isEqualTo(correlation.get().instanceId());
            assertThat(operationRow.key().runId()).isEqualTo(correlation.get().runId());
            assertThat(operationRow.primaryEventId()).isPositive();
            var operationDetails = operations.details(operationRow.key(), PageRequest.of(0, 50)).orElseThrow();
            assertThat(operationDetails.events().getTotalElements()).isPositive();
            assertThat(operationDetails.payload()).isNotNull().contains(correlation.get().operationId());

            // DG2-14.5: committed events from this same database reach the actual card command,
            // adapter and shared lane. Detached section cards must resolve their saved owner.
            var savedCard=f.tx.execute(status->f.em.find(PrdSpec.class,specificationId[0]));
            var materialCard=f.tx.execute(status->f.em.createQuery("from PrdSpecMtr",PrdSpecMtr.class).getSingleResult());
            var operationCard=f.tx.execute(status->f.em.createQuery("from PrdSpecOper",PrdSpecOper.class).getSingleResult());
            var emptyCard=f.tx.execute(status->f.em.find(PrdSpec.class,seed.empty()));
            assertThat(materialCard.getId()).isNotEqualTo(specificationId[0]);
            assertThat(operationCard.getId()).isNotEqualTo(specificationId[0]);
            long businessStatements=f.factory.getStatistics().getPrepareStatementCount();
            org.ip.views.admin.CardHistoryIntegrationAssertions.verify(f.factory,f.jdbc,null,
                    PrdSpec.class,savedCard,PrdSpec.class,specificationId[0],1);
            org.ip.views.admin.CardHistoryIntegrationAssertions.verify(f.factory,f.jdbc,null,
                    PrdSpecMtr.class,materialCard,PrdSpec.class,specificationId[0],1);
            org.ip.views.admin.CardHistoryIntegrationAssertions.verify(f.factory,f.jdbc,null,
                    PrdSpecOper.class,operationCard,PrdSpec.class,specificationId[0],1);
            org.ip.views.admin.CardHistoryIntegrationAssertions.verify(f.factory,f.jdbc,null,
                    PrdSpec.class,emptyCard,PrdSpec.class,seed.empty(),0);
            assertThat(f.factory.getStatistics().getPrepareStatementCount()).isEqualTo(businessStatements);

            var provenance = new LinkedHashMap<String, String>();
            provenance.put("PrdSpec:" + eventId, "real-save:history:real-save");
            provenance.putAll(fixedExamples(f));
            f.sink.flush();
            assertThat(f.sink.getState().failedBatches()).isZero();

            // Masked values are searchable by field, but not by hidden old/new/reference text.
            assertThat(service.count(new FieldHistory.Filter(null, null, "MaskFixture", null, null, Set.of(),
                    null, null, null, null, "HIDDEN-", null, null))).isZero();
            assertThat(service.count(new FieldHistory.Filter(null, null, "MaskFixture", null, null, Set.of(),
                    null, null, "secret", null, null, null, null))).isEqualTo(1);
            var maskId = id(f, "MaskFixture");
            assertThat(service.summaries(List.of(maskId)).get(maskId).toString())
                    .doesNotContain("HIDDEN-", "***");

            var limitId = id(f, "LimitFixture");
            var limitSummary = service.summaries(List.of(limitId)).get(limitId);
            assertThat(limitSummary.state()).isEqualTo(FieldHistory.SummaryState.READABLE);
            assertThat(limitSummary.sections()).isNotEmpty();
            assertThat(limitSummary.sections().getFirst().notices())
                    .contains(FieldHistory.SummaryNotice.ROWS_OMITTED);
            assertThat(limitSummary.sections().getFirst().rows().omitted()).isEqualTo(204L);

            var legacyId = id(f, "LegacyFixture");
            assertThat(service.search(new FieldHistory.Filter(null, null, "LegacyFixture", null, null,
                    Set.of(), null, null, "LegacyNote", "старое", null, null, null),
                    PageRequest.of(0, 20)).getContent()).extracting(FieldHistory.Row::id).containsExactly(legacyId);
            var legacySummary = service.summaries(List.of(legacyId)).get(legacyId);
            assertThat(legacySummary.notices()).contains(FieldHistory.SummaryNotice.CAPTURE_UNKNOWN);
            assertThat(service.details(legacyId).orElseThrow().row().payloadVersion()).isNull();
            assertThat(service.details(legacyId).orElseThrow().payload()).isEqualTo(legacy(f));

            var corruptId = id(f, "CorruptFixture");
            assertThat(service.summaries(List.of(corruptId)).get(corruptId).state())
                    .isEqualTo(FieldHistory.SummaryState.UNREADABLE);
            assertThat(service.details(corruptId).orElseThrow().payload()).isEqualTo("{}");

            var probe = new ProbeJdbc(f.source);
            var guardedHistory = new FieldAuditQueryService(probe);
            var guardedOperations = new OperationJournalService(probe);
            var reader = SecurityContextHolder.createEmptyContext();
            reader.setAuthentication(new UsernamePasswordAuthenticationToken("reader", "unused",
                    List.of(new SimpleGrantedAuthority("ROLE_USER"))));
            SecurityContextHolder.setContext(reader);
            assertThatThrownBy(() -> guardedHistory.search(byRecord, PageRequest.of(0, 20)))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedHistory.details(eventId)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedHistory.summaries(List.of(eventId))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedHistory.range("PrdSpec", String.valueOf(specificationId[0])))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedHistory.locate(byRecord, Sort.unsorted(), eventId, 0))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedHistory.fetch(byRecord, PageRequest.of(0, 20)))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedHistory.options(FieldHistory.Option.ENTITY, "Prd", Set.of(), 0, 20))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedOperations.search(operationFilter, PageRequest.of(0, 20)))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> guardedOperations.details(operationRow.key(), PageRequest.of(0, 20)))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(probe.total()).isZero();

            System.out.printf("FIELD_HISTORY_E2E product=%s event=%d operation=%s provenance=%s%n",
                    url.startsWith("jdbc:h2:") ? "H2" : "PostgreSQL", eventId,
                    correlation.get().operationId(), provenance);
        } finally {
            SecurityContextHolder.setContext(previousSecurity);
        }
    }

    private static Map<String, String> fixedExamples(FieldAuditTransactionsIT.Fixture f) {
        var provenance = new LinkedHashMap<String, String>();
        f.sink.acceptFieldChangeDurable(new FieldChangeRecord(FIXTURE_TIME, "UPDATE", "MaskFixture", "m1",
                "fixture-mask", "fixture-trace-mask", 1,
                "[{\"field\":\"secret\",\"old\":\"***\",\"new\":\"***\",\"oldValue\":{\"kind\":\"MASKED\"},"
                        + "\"newValue\":{\"kind\":\"MASKED\"},\"newReference\":{\"id\":\"HIDDEN-REF\"}}]",
                "MASK", "Mask fixture", 2, null, null, null));
        provenance.put("MaskFixture", "fixture:masked");
        f.sink.acceptFieldChangeDurable(new FieldChangeRecord(FIXTURE_TIME.plusSeconds(1), "UPDATE",
                "LimitFixture", "l1", "fixture-limit", "fixture-trace-limit", 1,
                "[{\"field\":\"Lines\",\"added\":205,\"removed\":0,\"changed\":0,\"totalRows\":205,"
                        + "\"storedRows\":1,\"omittedRows\":204,\"rowsTruncated\":true,\"rows\":[{\"id\":\"1\","
                        + "\"lineNumber\":\"1\",\"changes\":[{\"field\":\"quantity\",\"old\":\"1\",\"new\":\"2\"}]}]}]",
                "LIMIT", "Limit fixture", 2, null, null, null));
        provenance.put("LimitFixture", "fixture:limit-205-rows");
        f.sink.acceptFieldChangeDurable(new FieldChangeRecord(FIXTURE_TIME.plusSeconds(2), "UPDATE",
                "LegacyFixture", "g1", "fixture-legacy", "fixture-trace-legacy", 1,
                "[{\"field\":\"LegacyNote\",\"old\":\"старое\",\"new\":\"новое\"}]",
                "LEGACY", "Legacy fixture"));
        provenance.put("LegacyFixture", "fixture:legacy-unversioned");
        f.sink.acceptFieldChangeDurable(new FieldChangeRecord(FIXTURE_TIME.plusSeconds(3), "UPDATE",
                "CorruptFixture", "c1", "fixture-corrupt", "fixture-trace-corrupt", 1,
                "{}", "CORRUPT", "Corrupt fixture", 2, null, null, null));
        provenance.put("CorruptFixture", "fixture:valid-json-wrong-shape");
        return provenance;
    }

    private static String legacy(FieldAuditTransactionsIT.Fixture f) {
        return f.jdbc.queryForObject("SELECT payload FROM entity_change_log WHERE entity='LegacyFixture'", String.class);
    }

    private static long id(FieldAuditTransactionsIT.Fixture f, String entity) {
        return f.jdbc.queryForObject("SELECT id FROM entity_change_log WHERE entity=?", Long.class, entity);
    }

    private static List<String> names(JsonNode fields) {
        var result = new ArrayList<String>();
        fields.forEach(field -> result.add(field.path("field").asText()));
        return result;
    }

    private static JsonNode field(JsonNode fields, String name) {
        for (var value : fields) if (value.path("field").asText().equals(name)) return value;
        throw new AssertionError("Missing field " + name);
    }

    private record Seed(long journal, long nomenclature,long empty) { }

    private static final class ProbeJdbc extends JdbcTemplate {
        private final AtomicInteger calls = new AtomicInteger();
        ProbeJdbc(DataSource source) { super(source); }
        int total() { return calls.get(); }
        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            calls.incrementAndGet();
            return super.query(sql, mapper, args);
        }
        @Override public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            calls.incrementAndGet();
            return super.queryForObject(sql, type, args);
        }
    }
}
