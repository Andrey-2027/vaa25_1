package org.ipro.rls;

import jakarta.persistence.EntityManager;
import org.hibernate.proxy.HibernateProxy;
import org.ipro.crud.BaseEntity;
import org.ipro.telemetry.core.MdcKeys;
import org.ipro.telemetry.core.SecurityEventLogger;
import org.slf4j.MDC;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Обязательная server-side граница RLS для чтения и изменения сущностей.
 *
 * <p>Для protected entity неизвестный субъект, неполный descriptor значений либо
 * невозможность вычислить policy всегда означают отказ. Обычный пользователь с
 * корректным контекстом, но без row grants, получает mandatory predicate с sentinel.</p>
 */
public class RlsPolicyEnforcer {

    private final RlsDimensionRegistry registry;
    private final RlsReadGate readGate;
    private final RlsFilterActivator filterActivator;
    private final AccessService accessService;
    private final RlsCurrentUser currentUser;
    private final Optional<SecurityEventLogger> securityEventLogger;

    public RlsPolicyEnforcer(RlsDimensionRegistry registry,
                             RlsReadGate readGate,
                             RlsFilterActivator filterActivator,
                             AccessService accessService,
                             RlsCurrentUser currentUser) {
        this(registry, readGate, filterActivator, accessService, currentUser, Optional.empty());
    }

    public RlsPolicyEnforcer(RlsDimensionRegistry registry,
                             RlsReadGate readGate,
                             RlsFilterActivator filterActivator,
                             AccessService accessService,
                             RlsCurrentUser currentUser,
                             Optional<SecurityEventLogger> securityEventLogger) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.readGate = Objects.requireNonNull(readGate, "readGate");
        this.filterActivator = Objects.requireNonNull(filterActivator, "filterActivator");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.currentUser = Objects.requireNonNull(currentUser, "currentUser");
        this.securityEventLogger = Objects.requireNonNull(securityEventLogger,
            "securityEventLogger");
    }

    public boolean isProtected(Class<?> entityClass) {
        return registry.policyOf(entityClass).protectedEntity();
    }

    /** Проверяет CHECK_ONLY и устанавливает mandatory FILTERABLE predicates до query. */
    public boolean prepareRead(Class<?> entityClass, EntityManager entityManager) {
        RlsPolicyDescriptor policy = registry.policyOf(entityClass);
        if (!policy.protectedEntity() || RlsContext.isBypassed()) {
            return true;
        }
        String username = currentUser.requireAuthenticatedUsername();
        if (!readGate.canRead(policy.entityClass(), username)) {
            return false;
        }
        filterActivator.ensureRlsEnabled(entityManager);
        return true;
    }

    public void requireReadable(Class<?> entityClass, EntityManager entityManager) {
        if (!prepareRead(entityClass, entityManager)) {
            var failure = new RlsAccessDeniedException("Нет права чтения " + entityType(entityClass).getSimpleName(),
                entityType(entityClass), "READ");
            recordDenial(failure, currentUser.requireAuthenticatedUsername());
            throw failure;
        }
    }

    public void requireUpdate(Object entity) {
        Map<String, List<RlsCheckValue>> checks = requirePermission(entity, false);
        if (isProtected(entityType(entity)) && !RlsContext.isBypassed()) {
            RlsWriteAuthorization.grant(entity, RlsWriteAuthorization.Operation.WRITE, checks);
        }
    }

    public void requireDelete(Object entity) {
        Map<String, List<RlsCheckValue>> checks = requirePermission(entity, true);
        if (isProtected(entityType(entity)) && !RlsContext.isBypassed()) {
            RlsWriteAuthorization.grant(entity, RlsWriteAuthorization.Operation.DELETE, checks);
        }
    }

    /**
     * Фиксирует авторизацию canonical write для типа без RLS (ADR-0017 §9).
     *
     * <p>Вызывается только canonical write preflight — тем же местом, где {@link
     * #requireUpdate(Object)} решает строку. Для типа с измерениями это no-op: его
     * авторизация уже зафиксирована вместе с проверками строк. Реестр здесь тот же самый,
     * что держит слушатель границы, поэтому запись и проверка flush всегда говорят об одном
     * наборе типов.</p>
     */
    public void recordCanonicalWrite(Object entity) {
        RlsWriteGuardBridge.recordCanonicalWrite(registry, entity);
    }

    /** То же для удаления: право на {@code DELETE} решено на preflight, flush лишь потребляет. */
    public void recordCanonicalDelete(Object entity) {
        RlsWriteGuardBridge.recordCanonicalDelete(registry, entity);
    }

    private Map<String, List<RlsCheckValue>> requirePermission(Object entity, boolean delete) {
        Objects.requireNonNull(entity, "entity");
        Class<?> entityClass = entityType(entity);
        RlsPolicyDescriptor policy = registry.policyOf(entityClass);
        if (!policy.protectedEntity() || RlsContext.isBypassed()) {
            return Map.of();
        }
        String username = currentUser.requireAuthenticatedUsername();
        Map<String, List<RlsCheckValue>> checks = policy.checksOf(entity);
        for (String dimension : policy.dimensions().keySet()) {
            List<RlsCheckValue> values = checks.get(dimension);
            if (values == null || values.isEmpty()) {
                throw new IllegalStateException("RLS dimension " + dimension + " of "
                    + entityClass.getName() + " has no check values");
            }
            for (RlsCheckValue value : values) {
                if (value == null) {
                    throw new IllegalStateException("Null RLS check in " + entityClass.getName()
                        + " for dimension " + dimension);
                }
                if (value instanceof RlsCheckValue.NotApplicable) {
                    continue;
                }
                Long id = ((RlsCheckValue.Check) value).id();
                boolean allowed = delete
                    ? accessService.canDelete(dimension, id, username)
                    : accessService.canUpdate(dimension, id, username);
                if (!allowed) {
                    String operation = delete ? "DELETE"
                        : entity instanceof BaseEntity record && record.getId() == null ? "CREATE" : "UPDATE";
                    var failure = new RlsAccessDeniedException("Нет прав на "
                        + (delete ? "удаление" : "изменение") + " (измерение "
                        + dimension + (id == null ? ", создание новой записи" : ", id=" + id) + ")",
                        entityClass, operation, dimension, id);
                    recordDenial(failure, username);
                    throw failure;
                }
            }
        }
        return checks;
    }

    private void recordDenial(RlsAccessDeniedException failure, String username) {
        securityEventLogger.ifPresent(logger -> logger.recordDenial(failure, null, username, MDC.get(MdcKeys.TRACE_ID)));
    }

    private static Class<?> entityType(Object entity) {
        if (entity instanceof HibernateProxy proxy) {
            return proxy.getHibernateLazyInitializer().getPersistentClass();
        }
        return entity.getClass();
    }

    private static Class<?> entityType(Class<?> entityClass) {
        return entityClass;
    }
}
