package org.ipro.telemetry.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/** Administrator-only, read-only search of saved field history. One row per saved event. */
public interface FieldHistory {
    /** Page and exact count share one database snapshot. Payload is not returned in list rows. */
    Page<Row> search(Filter filter, Pageable pageable);
    /** Exact count using the same predicates, without fetching a page or its payloads. */
    long count(Filter filter);
    /** Original saved details; absence means the event no longer exists. */
    Optional<Details> details(long eventId);
    /** One batch SELECT for at most 200 distinct positive IDs. No business entity lookups.
     * Every requested ID has a result, including concurrently deleted events (MISSING).
     * Empty input performs no SQL. Does not share the earlier search call's snapshot. */
    Map<Long, Summary> summaries(List<Long> eventIds);

    enum SummaryState { READABLE, MISSING, ABSENT, UNREADABLE, UNSUPPORTED_VERSION }
    enum SummaryNotice {
        CAPTURE_UNKNOWN, ROWS_OMITTED, FIELDS_OMITTED, SECTIONS_OMITTED,
        PAYLOAD_TRUNCATED, VALUES_TRUNCATED, RECORD_LABEL_TRUNCATED, SUMMARY_TRUNCATED
    }
    /** Null counters mean unknown, never an inferred zero for legacy data. */
    record RowCounts(Long added, Long removed, Long changed, Long total, Long stored, Long omitted) { }
    /** Bounded list of saved field paths, without old/new values, references or raw JSON.
     * READABLE does not imply complete capture; callers must also show notices. */
    record Summary(long eventId, SummaryState state, List<String> fields, RowCounts rows,
                   Set<SummaryNotice> notices) {
        public Summary {
            Objects.requireNonNull(state,"state");Objects.requireNonNull(rows,"rows");
            fields=List.copyOf(fields);notices=Set.copyOf(notices);
        }
    }

    enum Action { INSERT, UPDATE, DELETE }

    /** Conditions are ANDed, actions are ORed. A value belongs to the selected field, if any.
     * quickText searches metadata OR allowed payload fragments of the same event.
     * Time bounds are [from,to); the caller converts calendar dates in its explicit zone. */
    record Filter(Instant from, Instant to, String entity, String entityId, String userId,
                  Set<Action> actions, String recordCode, String recordName, String fieldPath,
                  String valueText, String quickText, String traceId) {
        public Filter {
            if(from!=null && to!=null && !from.isBefore(to))throw new IllegalArgumentException("Empty history period");
            entity=clean(entity,200);entityId=clean(entityId,100);userId=clean(userId,100);
            recordCode=clean(recordCode,200);recordName=clean(recordName,500);fieldPath=clean(fieldPath,512);
            valueText=clean(valueText,512);quickText=clean(quickText,512);traceId=clean(traceId,40);
            if(actions==null)actions=Set.of();
            else {
                if(actions.stream().anyMatch(Objects::isNull))throw new IllegalArgumentException("Null history action");
                actions=Set.copyOf(actions);
            }
        }
        public static Filter all(){return new Filter(null,null,null,null,null,Set.of(),null,null,null,null,null,null);}
    }

    /** Saved labels only. payloadAvailable means stored content exists, not that it is complete/readable. */
    record Row(long id, Instant changedAt, String changeType, String entity, String entityId,
               String userId, String traceId, Integer fieldCount, String recordCode, String recordName,
               Integer payloadVersion, boolean payloadAvailable) {
        public boolean historicalNameAvailable(){return recordName!=null && !recordName.isBlank();}
        public boolean historicalCodeAvailable(){return recordCode!=null && !recordCode.isBlank();}
    }

    record Details(Row row, String payload) {
        public Details {Objects.requireNonNull(row,"row");}
    }

    private static String clean(String value,int maximum) {
        if(value==null || value.isBlank())return null;
        value=value.strip();
        if(value.length()>maximum)throw new IllegalArgumentException("History condition exceeds "+maximum+" characters");
        return value;
    }
}
