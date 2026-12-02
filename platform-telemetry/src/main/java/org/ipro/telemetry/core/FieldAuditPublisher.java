package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import jakarta.transaction.Status;
import org.hibernate.Transaction;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.FieldChangeRecord;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Transaction-owned capture; completion callbacks use immutable records, never JPA state. */
final class FieldAuditPublisher {
    private static final Map<Transaction,Batch> NATIVE = new WeakHashMap<>();
    private FieldAuditPublisher() { }

    static void capture(String entity,String id,Operation operation,SharedSessionContractImplementor session,
                        Consumer<FieldAuditAccumulator> change) {
        Batch batch=springBatch();
        if(batch==null && session.isTransactionInProgress())batch=nativeBatch(session.getTransaction());
        if(batch!=null){
            // traceId can be shared by independent operations in the same request.
            // Retain the completed operation's identity across commit-time flush.
            var key=new Key(operation==null?OperationContext.lastCompletedOperationId():operation.getOperationId(),entity,id);
            var bucket=batch.changes.computeIfAbsent(key,k->new Bucket(new FieldAuditAccumulator(entity,id),TelemetryBridge.getSink()));
            change.accept(bucket.accumulator);
        } else if(operation!=null) {
            change.accept(operation.fieldAudit(entity,id));
        } else {
            var accumulator=new FieldAuditAccumulator(entity,id);change.accept(accumulator);
            if(!accumulator.isEmpty())publish(accumulator.toRecord(),TelemetryBridge.getSink());
        }
    }

    static void publish(FieldChangeRecord snapshot,EventSink sink) {
        Batch batch=springBatch();
        if(batch==null)write(new Pending(snapshot,sink));
        else batch.completed.add(new Pending(snapshot,sink));
    }

    private static Batch springBatch() {
        if(!TransactionSynchronizationManager.isActualTransactionActive())return null;
        if(!TransactionSynchronizationManager.isSynchronizationActive())return null;
        for(var synchronization:TransactionSynchronizationManager.getSynchronizations())
            if(synchronization instanceof Batch batch)return batch;
        var batch=new Batch();TransactionSynchronizationManager.registerSynchronization(batch);return batch;
    }

    private static Batch nativeBatch(Transaction transaction) {
        synchronized(NATIVE){
            var existing=NATIVE.get(transaction);if(existing!=null)return existing;
            var batch=new Batch();
            transaction.registerSynchronization(new jakarta.transaction.Synchronization(){
                @Override public void beforeCompletion(){ }
                @Override public void afterCompletion(int status){
                    synchronized(NATIVE){NATIVE.remove(transaction);}
                    try{if(status==Status.STATUS_COMMITTED)batch.afterCommit();}finally{batch.clear();}
                }
            });
            NATIVE.put(transaction,batch);return batch;
        }
    }

    private static void write(Pending pending) {
        try{pending.sink.acceptFieldChangeDurable(pending.snapshot);}
        catch(RuntimeException failure){LoggerFactory.getLogger("ipro.telemetry.field-audit")
                .warn("field audit publication failed after business completion: {}",failure.toString());}
    }

    private record Key(String operationId,String entity,String id) { }
    private record Pending(FieldChangeRecord snapshot,EventSink sink) { }
    private static final class Bucket {
        final FieldAuditAccumulator accumulator;final EventSink sink;
        Bucket(FieldAuditAccumulator accumulator,EventSink sink){this.accumulator=accumulator;this.sink=sink;}
    }
    private static final class Batch implements TransactionSynchronization {
        final Map<Key,Bucket> changes=new LinkedHashMap<>();
        final List<Pending> completed=new ArrayList<>();
        @Override public void afterCommit(){
            var snapshots=new ArrayList<Pending>(completed);
            // Accumulators contain sanitized values and reference snapshots only; no JPA access.
            changes.values().forEach(b->{
                try {if(!b.accumulator.isEmpty())snapshots.add(new Pending(b.accumulator.toRecord(),b.sink));}
                catch(RuntimeException failure){LoggerFactory.getLogger("ipro.telemetry.field-audit")
                        .warn("field audit serialization failed after business completion: {}",failure.toString());}
            });
            // Release capture state before entering a separate sink transaction.
            clear();snapshots.forEach(FieldAuditPublisher::write);
        }
        @Override public void afterCompletion(int status){clear();}
        void clear(){changes.clear();completed.clear();}
    }
}
