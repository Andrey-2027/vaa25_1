package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.UUID;

/** Associates records using exception identity while the synchronous request or operation is active. */
public final class ErrorOccurrences {
    private static final int MAX_TRACKED_EXCEPTIONS = 256;
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private ErrorOccurrences() { }

    public record Reference(String occurrenceId, String operationId, String traceId, Instant occurredAt,
                            OperationDetails.Origin origin) {
        public Reference(String occurrenceId,String operationId,String traceId,Instant occurredAt) {
            this(occurrenceId,operationId,traceId,occurredAt,null);
        }
    }

    public interface Scope extends AutoCloseable {
        @Override void close();
    }

    public static Scope openRequest(String traceId) {
        Context previous = CURRENT.get();
        var request = new Context(traceId);
        CURRENT.set(request);
        return () -> {
            request.references = null;
            restore(previous);
        };
    }

    public static Scope openOperation(String operationId, String traceId) {
        return openOperation(operationId,traceId,null);
    }

    public static Scope openOperation(String operationId, String traceId, OperationDetails.Origin origin) {
        Context value = CURRENT.get();
        boolean local = value == null;
        Context context = local ? new Context(traceId) : value;
        Operation previous = context.operation;
        context.operation = new Operation(operationId, traceId, origin);
        if (local) {
            CURRENT.set(context);
        }
        return () -> {
            context.operation = previous;
            if (local) {
                context.references = null;
                CURRENT.remove();
            }
        };
    }

    /** The fallback trace is only needed when called outside the instrumented request/operation. */
    public static Reference identify(Throwable failure, String fallbackTraceId) {
        Context context = CURRENT.get();
        if (context == null) {
            return fresh(null, fallbackTraceId);
        }
        Operation operation = context.operation;
        if (context.references == null) {
            context.references = new IdentityHashMap<>();
        }
        var references = context.references;
        var exceptions = ErrorDetails.scan(failure).exceptions();
        Reference reference = null;
        for (Throwable exception : exceptions) {
            Reference saved = references.get(exception);
            if (saved != null && (operation == null || saved.operationId() == null
                    || operation.id().equals(saved.operationId()))) {
                reference = saved;
                break;
            }
        }
        if (reference == null) {
            reference = fresh(operation, context.traceId);
        } else if (operation != null && reference.operationId() == null) {
            Reference previous = reference;
            reference = new Reference(previous.occurrenceId(), operation.id(), operation.traceId(), previous.occurredAt(), operation.origin());
            Reference updated = reference;
            references.replaceAll((exception, saved) -> saved == previous ? updated : saved);
        }
        for (Throwable exception : exceptions.reversed()) {
            boolean known = references.containsKey(exception);
            if (known ? operation != null : references.size() < MAX_TRACKED_EXCEPTIONS) {
                references.put(exception, reference);
            }
        }
        return reference;
    }

    /** Records one security witness across enforcement, operation completion and UI in the same request. */
    public static void reportAccessDenialOnce(Reference reference, Runnable report) {
        Context context = CURRENT.get();
        if (context == null) {
            report.run();
            return;
        }
        if (context.reportedDenials == null) context.reportedDenials = new HashSet<>();
        String id = reference.occurrenceId();
        if (context.reportedDenials.contains(id)) return;
        boolean tracked = context.reportedDenials.size() < MAX_TRACKED_EXCEPTIONS;
        if (tracked) context.reportedDenials.add(id);
        try {
            report.run();
        } catch (RuntimeException failure) {
            if (tracked) context.reportedDenials.remove(id);
            throw failure;
        }
    }

    static ErrorFingerprint fingerprint(ErrorDetails details, String occurrenceId) {
        Context context = CURRENT.get();
        if (context == null) return ErrorFingerprint.from(details, occurrenceId);
        if (context.fingerprints == null) context.fingerprints = new HashMap<>();
        var known = context.fingerprints.get(occurrenceId);
        if (known != null) return known;
        var fingerprint = ErrorFingerprint.from(details, occurrenceId);
        if (context.fingerprints.size() < MAX_TRACKED_EXCEPTIONS && fingerprint != null) {
            context.fingerprints.put(occurrenceId, fingerprint);
        }
        return fingerprint;
    }

    private static Reference fresh(Operation operation, String traceId) {
        return new Reference(UUID.randomUUID().toString(), operation == null ? null : operation.id(),
                operation == null ? traceId : operation.traceId(), Instant.now(), operation == null ? null : operation.origin());
    }

    private static void restore(Context previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    private record Operation(String id, String traceId, OperationDetails.Origin origin) { }

    private static final class Context {
        private final String traceId;
        private IdentityHashMap<Throwable, Reference> references;
        private HashSet<String> reportedDenials;
        private HashMap<String, ErrorFingerprint> fingerprints;
        private Operation operation;

        private Context(String traceId) {
            this.traceId = traceId;
        }
    }
}
