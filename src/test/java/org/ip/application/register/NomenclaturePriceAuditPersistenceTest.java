package org.ip.application.register;

import jakarta.persistence.EntityManager;
import jakarta.persistence.OptimisticLockException;
import org.ip.Application;
import org.ip.config.DataInitializer;
import org.ip.model.Nomenclature;
import org.ip.model.NomenclaturePrice;
import org.ip.model.UnitOfMeasurement;
import org.ipro.crud.ValidationException;
import org.ipro.data.EntityDataAccess;
import org.ipro.register.RegisterKeyChangePermissions;
import org.ipro.register.RegisterKeyChanges;
import org.ipro.register.RegisterKeyWritePermissions;
import org.ipro.rls.AccessGrant;
import org.ipro.rls.c5.C5PermissionKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Аудит команд регистра пишется публикацией после commit, поэтому проверки чтения журнала
 * обязаны иметь явные границы commit. В {@code NomenclaturePricePersistenceTest} тестовая
 * транзакция откатывается в конце, и публикация после commit там не наступает вовсе: чтение
 * журнала внутри незакоммиченной транзакции проверяло бы отсутствие записи, а не её отсутствие
 * в результате операции. Здесь каждый шаг команды коммитится своим TransactionTemplate.
 */
@SpringBootTest(classes = Application.class)
class NomenclaturePriceAuditPersistenceTest {

    private static final LocalDateTime DAY = LocalDateTime.of(2026, 10, 1, 0, 0);

    @MockitoBean
    private DataInitializer dataInitializer;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityDataAccess access;

    @Autowired
    private RegisterKeyChanges keyChanges;

    @Autowired
    private NomenclaturePriceService prices;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired private org.ipro.register.RegisterRegistry historyRegisters;

    private String username;

    private Long unitId;

    private Long nomenclatureId;

    @BeforeEach
    void setUp() {
        String code = "rp" + UUID.randomUUID().toString().substring(0, 8);
        username = code;
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(code, "n/a", List.of()));
        nomenclatureId = inTransaction(status -> {
            AccessGrant grant = new AccessGrant();
            grant.setSubjectType(AccessGrant.SubjectType.USER);
            grant.setSubjectKey(code);
            grant.setDimension("ENTITY:" + NomenclaturePrice.class.getName());
            grant.setCanRead(true);
            entityManager.persist(grant);
            // ADR-0017: операция — отдельное право; запись цены без этой строки отклоняется C5.
            AccessGrant operations = new AccessGrant();
            operations.setSubjectType(AccessGrant.SubjectType.USER);
            operations.setSubjectKey(code);
            operations.setDimension(C5PermissionKeys.entityOperations(NomenclaturePrice.class));
            operations.setCanUpdate(true);
            operations.setCanDelete(true);
            entityManager.persist(operations);
            UnitOfMeasurement unit = new UnitOfMeasurement(code, "Тестовая единица", code);
            entityManager.persist(unit);
            Nomenclature nomenclature = new Nomenclature(code, "Тестовая номенклатура", unit);
            entityManager.persist(nomenclature);
            entityManager.flush();
            unitId = unit.getId();
            return nomenclature.getId();
        });
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void dedicatedKeyChangeKeepsIdAndResourceAndNormalizesThePeriod() {
        var row = createPrice();
        grantKeyChange();
        Nomenclature second = inTransaction(status -> {
            Nomenclature value = new Nomenclature("x" + username, "Другая",
                entityManager.find(UnitOfMeasurement.class, unitId));
            entityManager.persist(value);
            entityManager.flush();
            return value;
        });
        long version = row.getVersion();
        var changed = keyChanges.change(NomenclaturePrice.class, row.getId(), version,
            Map.of("nomenclature", second.getId()), DAY.plusDays(1).plusHours(15));
        assertThat(changed.getId()).isEqualTo(row.getId());
        assertThat(changed.getVersion()).isEqualTo(version + 1);
        var stored = load(row.getId());
        assertThat(stored.getNomenclature().getId()).isEqualTo(second.getId());
        assertThat(stored.getPeriod()).isEqualTo(DAY.plusDays(1));
        assertThat(stored.getPrice()).isEqualByComparingTo("100");
        var audit = jdbc.queryForMap(
            "select user_id, field_count, payload from entity_change_log where entity = ? and entity_id = ?",
            "NomenclaturePrice", row.getId().toString());
        assertThat(audit.get("USER_ID")).isEqualTo(username);
        assertThat(((Number) audit.get("FIELD_COUNT")).intValue()).isEqualTo(2);
        assertThat(jdbc.queryForObject(
            "select payload from entity_change_log where entity = ? and entity_id = ?",
            String.class, "NomenclaturePrice", row.getId().toString()))
            .contains("change-register-key:NomenclaturePrice");
    }

    @Test
    void normalizedKeyNoOpDoesNotAdvanceVersionOrWriteAudit() {
        var row = createPrice();
        grantKeyChange();
        long version = row.getVersion();
        keyChanges.change(NomenclaturePrice.class, row.getId(), version,
            Map.of("nomenclature", nomenclatureId), DAY.plusHours(12));
        assertThat(load(row.getId()).getVersion()).isEqualTo(version);
        assertThat(auditCount(row)).isZero();
    }

    @Test
    void keyWriteUpsertsThePriceAndRepeatingTheSameResourceIsANoOp() {
        grantKeyWrite(false);

        NomenclaturePrice created = prices.setPrice(nomenclature(), DAY.plusHours(9), new BigDecimal("120"));
        assertThat(created.getPeriod()).as("период дня нормализуется ключом").isEqualTo(DAY);
        assertThat(created.getPrice()).isEqualByComparingTo("120");
        assertThat(created.getVersion()).isZero();
        assertThat(auditCount(created)).isEqualTo(1);
        assertThat(auditPayload(created)).singleElement().satisfies(payload -> {
            var changes = auditChanges(payload);
            assertThat(changes).as("создание: и ключ, и ресурс — новые значения")
                .allSatisfy(change -> assertThat(change).containsEntry("old", "")
                    .containsEntry("operation", "set-register-key:NomenclaturePrice"));
            assertThat(changes).anySatisfy(change -> assertThat(change)
                .containsEntry("field", "price").containsEntry("new", "120"));
            assertThat(changes).anySatisfy(change -> assertThat(change)
                .containsEntry("field", "nomenclature").containsEntry("new", nomenclatureId.toString()));
        });

        NomenclaturePrice repeated = prices.setPrice(nomenclature(), DAY, new BigDecimal("120.0000"));
        assertThat(repeated.getVersion()).as("повтор тех же ресурсов не двигает версию").isZero();
        assertThat(auditCount(created)).as("no-op не пишет аудит").isEqualTo(1);

        NomenclaturePrice changed = prices.setPrice(nomenclature(), DAY, new BigDecimal("150"));
        assertThat(changed.getId()).isEqualTo(created.getId());
        assertThat(changed.getVersion()).isEqualTo(1);
        assertThat(auditCount(created)).isEqualTo(2);
        assertThat(auditPayload(created)).anySatisfy(payload -> assertThat(payload)
            .contains("set-register-key:NomenclaturePrice").contains("120").contains("150"));
        org.ip.views.admin.CardHistoryIntegrationAssertions.verify(entityManager.getEntityManagerFactory(),jdbc,
            historyRegisters,NomenclaturePrice.class,changed,NomenclaturePrice.class,changed.getId(),2);
    }

    @Test
    void priceRemovalRequiresTheVersionAndReportsAnAbsentRow() {
        grantKeyWrite(true);
        NomenclaturePrice row = prices.setPrice(nomenclature(), DAY, new BigDecimal("100"));

        assertThatThrownBy(() -> prices.removePrice(nomenclature(), DAY, null))
            .isInstanceOf(ValidationException.class).hasMessageContaining("исходная версия");
        assertThatThrownBy(() -> prices.removePrice(nomenclature(), DAY, row.getVersion() + 1))
            .isInstanceOf(OptimisticLockException.class);
        assertThat(prices.priceOn(nomenclature(), DAY)).hasValueSatisfying(value ->
            assertThat(value).isEqualByComparingTo("100"));
        assertThat(prices.removePrice(nomenclature(), DAY, row.getVersion())).isTrue();
        assertThat(prices.removePrice(nomenclature(), DAY, row.getVersion()))
            .as("строки уже нет — факт, а не исключение").isFalse();
        assertThat(auditPayload(row)).anySatisfy(payload -> assertThat(auditChanges(payload))
            .allSatisfy(change -> assertThat(change)
                .containsEntry("operation", "delete-register-key:NomenclaturePrice")
                .containsEntry("new", "")));
    }

    private NomenclaturePrice createPrice() {
        return inTransaction(status -> access.create(NomenclaturePrice.class,
            new NomenclaturePrice(entityManager.getReference(Nomenclature.class, nomenclatureId),
                DAY, new BigDecimal("100.00"))));
    }

    private NomenclaturePrice load(Long id) {
        return inTransaction(status -> entityManager.find(NomenclaturePrice.class, id));
    }

    private Nomenclature nomenclature() {
        return inTransaction(status -> entityManager.find(Nomenclature.class, nomenclatureId));
    }

    private long auditCount(NomenclaturePrice row) {
        return jdbc.queryForObject("select count(*) from entity_change_log where entity = ? and entity_id = ?",
            Long.class, "NomenclaturePrice", row.getId().toString());
    }

    private List<String> auditPayload(NomenclaturePrice row) {
        return jdbc.queryForList("select payload from entity_change_log where entity = ? and entity_id = ?",
            String.class, "NomenclaturePrice", row.getId().toString());
    }

    private static List<Map<String, String>> auditChanges(String payload) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(payload,
                new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, String>>>() { });
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new AssertionError("Invalid register audit JSON", failure);
        }
    }

    private void grantKeyChange() {
        grant(C5PermissionKeys.action(RegisterKeyChangePermissions.permissionId(NomenclaturePrice.class)), true);
        grant(C5PermissionKeys.entityRead(Nomenclature.class), false);
    }

    private void grantKeyWrite(boolean delete) {
        grant(C5PermissionKeys.action(RegisterKeyWritePermissions.setPermissionId(NomenclaturePrice.class)), true);
        if (delete) {
            grant(C5PermissionKeys.action(RegisterKeyWritePermissions.deletePermissionId(NomenclaturePrice.class)), true);
        }
        grant(C5PermissionKeys.entityRead(Nomenclature.class), false);
    }

    private void grant(String key, boolean update) {
        inTransactionWithoutResult(status -> {
            AccessGrant value = new AccessGrant();
            value.setSubjectType(AccessGrant.SubjectType.USER);
            value.setSubjectKey(username);
            value.setDimension(key);
            value.setCanRead(!update);
            value.setCanUpdate(update);
            entityManager.persist(value);
        });
    }

    private <T> T inTransaction(org.springframework.transaction.support.TransactionCallback<T> action) {
        return new TransactionTemplate(transactionManager).execute(action);
    }

    private void inTransactionWithoutResult(
            java.util.function.Consumer<org.springframework.transaction.TransactionStatus> action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(action);
    }
}
