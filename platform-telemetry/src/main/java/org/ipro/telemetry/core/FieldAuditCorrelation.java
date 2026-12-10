package org.ipro.telemetry.core;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Immutable identity captured while an operation is alive, never from last-completed thread state. */
record FieldAuditCorrelation(String operationId, String instanceId, String runId, String traceId) {
    static FieldAuditCorrelation of(Operation operation) {
        return new FieldAuditCorrelation(operation.getOperationId(), operation.getOrigin().instanceId(),
                operation.getOrigin().runId(), operation.getTraceId());
    }

    static void participate(Operation operation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        Participation participation = participation();
        if (participation == null) {
            participation = new Participation();
            TransactionSynchronizationManager.registerSynchronization(participation);
        }
        var captured = of(operation);
        if (participation.identity == null) participation.identity = captured;
        else if (!participation.identity.equals(captured)) participation.ambiguous = true;
    }

    static FieldAuditCorrelation capture(Operation operation) {
        if (operation != null) {
            participate(operation);
            return of(operation);
        }
        var participation = participation();
        return participation == null || participation.ambiguous ? null : participation.identity;
    }

    private static Participation participation() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) return null;
        for (var synchronization : TransactionSynchronizationManager.getSynchronizations())
            if (synchronization instanceof Participation participation) return participation;
        return null;
    }

    private static final class Participation implements TransactionSynchronization {
        FieldAuditCorrelation identity;
        boolean ambiguous;
        @Override public void afterCompletion(int status) { identity = null; }
    }
}
