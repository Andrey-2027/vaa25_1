package org.ipro.rls;

import org.ipro.telemetry.api.AccessDenial;
import org.springframework.security.access.AccessDeniedException;

/** Отказ RLS, сформированный до выполнения защищённого persistence operation. */
public class RlsAccessDeniedException extends AccessDeniedException implements AccessDenial.Source {

    private final Class<?> entityType;
    private final String operation;
    private final String dimension;
    private final Long dimensionValueId;

    public RlsAccessDeniedException(String message) {
        super(message);
        this.entityType = null;
        this.operation = null;
        this.dimension = null;
        this.dimensionValueId = null;
    }

    public RlsAccessDeniedException(String message, Class<?> entityType, String operation) {
        this(message, entityType, operation, null);
    }

    public RlsAccessDeniedException(String message, Class<?> entityType, String operation, String dimension) {
        this(message, entityType, operation, dimension, null);
    }

    RlsAccessDeniedException(String message, Class<?> entityType, String operation, String dimension, Long dimensionValueId) {
        super(message);
        this.entityType = java.util.Objects.requireNonNull(entityType, "entityType");
        this.operation = java.util.Objects.requireNonNull(operation, "operation");
        this.dimension = dimension;
        this.dimensionValueId = dimensionValueId;
    }

    public Class<?> entityType() { return entityType; }

    public String operation() { return operation; }

    public String dimension() { return dimension; }

    @Override
    public AccessDenial accessDenial() {
        return new AccessDenial("rls", "RLS_DENIED", operation, dimension == null ? null : "RLS:" + dimension,
                null, null, dimension, dimensionValueId, entityType == null ? null : entityType.getName(), getMessage());
    }
}
