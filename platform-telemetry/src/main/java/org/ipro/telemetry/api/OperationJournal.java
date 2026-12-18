package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

/** Administrator-only, read-only view of operations and their persisted evidence. */
public interface OperationJournal {
    Page<Row> search(Filter filter, Pageable pageable);
    Optional<Details> details(Key key, Pageable eventsPage);
    /** Resolve the persisted event's operation/origin; prefer that event's original payload when present. */
    Optional<Details> detailsForEvent(long eventId, Pageable eventsPage);

    /** One latest TRACE header for this exact login/window. Does not read payload or count the journal. */
    default Optional<SavedTrace> findTrace(java.util.UUID sessionKey, java.util.UUID windowId) {
        throw new UnsupportedOperationException("Addressed TRACE lookup is unavailable");
    }
    /** Recheck event ownership before reading its original payload; never substitute another event's tree. */
    default Optional<Details> traceDetails(java.util.UUID sessionKey, java.util.UUID windowId, long eventId, Pageable eventsPage) {
        throw new UnsupportedOperationException("Addressed TRACE details are unavailable");
    }
    record SavedTrace(long eventId, Instant startedAt, String operation, Double durationMs) { }

    /** Locate a stable operation key in the same filtered, deterministically ordered server result. */
    default Optional<Position> locate(Filter filter, Sort sort, Key key) {
        throw new UnsupportedOperationException("Operation positions are unavailable in this implementation");
    }
    record Position(Row row, long index, long total) { }

    /** A missing operationId means an independent historical event, never a Trace-ID group. */
    record Key(String operationId, String instanceId, String runId, Long eventId) {
        public Key {
            operationId = clean(operationId); instanceId = clean(instanceId); runId = clean(runId);
            if ((operationId == null) == (eventId == null)) {
                throw new IllegalArgumentException("Supply operationId or independent eventId");
            }
            if (eventId != null && eventId < 1) throw new IllegalArgumentException("Invalid eventId");
        }
    }

    enum Outcome { OK, SLOW, WARNING, ERROR, DENIED }
    enum Mode { ACTIONS_AND_PROBLEMS, ALL }

    /** Exact persisted identity, without case folding, substring matching or trimming. */
    record Scope(String user, String sessionKey, String instanceId, String runId, String operationId) {
        public Scope {
            if (user == null && sessionKey == null && instanceId == null && runId == null && operationId == null)
                throw new IllegalArgumentException("Empty journal scope");
            for (String value : new String[]{user, sessionKey, instanceId, runId, operationId})
                if (value != null && value.isBlank()) throw new IllegalArgumentException("Blank journal identity");
        }
    }

    /** Text filters match the same evidence row; outcome and duration refer to the whole operation.
     * Period/exact identifiers select matching evidence; the result retains all available related events. */
    record Filter(Instant from, Instant to, Mode mode, String text, String category, String user,
                  String operation, String entity, Outcome outcome, Long minDurationMs,
                  boolean n1Only, String exactId, String traceId, Scope scope) {
        public Filter(Instant from, Instant to, Mode mode, String text, String category, String user,
                      String operation, String entity, Outcome outcome, Long minDurationMs,
                      boolean n1Only, String exactId, String traceId) {
            this(from, to, mode, text, category, user, operation, entity, outcome, minDurationMs, n1Only, exactId, traceId, null);
        }
        public Filter {
            if (from != null && to != null && !from.isBefore(to)) throw new IllegalArgumentException("Empty period");
            if (minDurationMs != null && minDurationMs < 0) throw new IllegalArgumentException("Negative duration");
            mode = mode == null ? Mode.ACTIONS_AND_PROBLEMS : mode;
            text = clean(text); category = clean(category); user = clean(user);
            operation = clean(operation); entity = clean(entity); exactId = clean(exactId); traceId = clean(traceId);
        }
        public static Filter defaults(Instant from, Instant to) {
            return new Filter(from, to, Mode.ACTIONS_AND_PROBLEMS, null, null, null, null, null, null, null, false, null, null);
        }
    }

    /** No payload in a list row. matchedEventId explains which evidence satisfied the current filters. */
    record Row(Key key, long primaryEventId, long matchedEventId, Instant startedAt, String category,
               String user, String operation, String entity, String entityId, Double durationMs,
               Integer sqlCount, Double sqlTotalMs, Outcome outcome, boolean n1, long eventCount,
               String traceId, String diagnosticCode, String build, String errorMessage) { }

    record Event(long id, String category, String level, Instant startedAt, String operation,
                 String user, String traceId, String diagnosticCode, String occurrenceId, String errorMessage) { }

    /** A single original payload is selected deterministically; trees are never merged. */
    record Details(Row operation, Long payloadEventId, String payload, Page<Event> events) { }

    private static String clean(String value) { return value == null || value.isBlank() ? null : value.strip(); }
}
