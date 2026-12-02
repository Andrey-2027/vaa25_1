package org.ipro.telemetry.api;

import org.springframework.security.access.AccessDeniedException;

/** Classification shared by operation and UI telemetry. */
public enum FailureKind {
    UNEXPECTED, ACCESS_DENIED, VALIDATION, CLIENT_ABORT;

    public static FailureKind classify(Throwable failure) {
        return ErrorDetails.scan(failure).exceptions().stream()
                .map(FailureKind::classifyCause)
                .filter(kind -> kind != UNEXPECTED)
                .findFirst().orElse(UNEXPECTED);
    }

    private static FailureKind classifyCause(Throwable cause) {
        if (cause instanceof AccessDeniedException) return ACCESS_DENIED;
        // These optional exception types are owned by higher layers or the servlet container.
        for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
            switch (type.getName()) {
                case "org.apache.catalina.connector.ClientAbortException": return CLIENT_ABORT;
                case "org.ipro.crud.ValidationException", "com.vaadin.flow.data.binder.ValidationException",
                     "jakarta.validation.ConstraintViolationException": return VALIDATION;
                default: break;
            }
        }
        return UNEXPECTED;
    }
}
