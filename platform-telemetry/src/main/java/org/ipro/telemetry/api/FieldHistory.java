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
    /** Saved extent for one record, independent of the current list period. */
    default Optional<Range> range(String entity,String entityId) {
        throw new UnsupportedOperationException("History range is unavailable");
    }
    record Range(Instant first,Instant last,long total) { }
    /** Stable server position or its neighbour in the same filtered order; step is -1, 0 or 1. */
    default Optional<Position> locate(Filter filter,org.springframework.data.domain.Sort sort,long eventId,int step) {
        throw new UnsupportedOperationException("History positions are unavailable");
    }
    record Position(Row row,long index,long total) { }
    /** Bounded range without total. Native implementation performs no COUNT.
     * Separate count/fetch calls do not share a snapshot. Default preserves existing implementors. */
    default List<Row> fetch(Filter filter, Pageable pageable) { return List.copyOf(search(filter,pageable).getContent()); }
    enum Option { ENTITY, USER_ID }
    /** Searchable saved keys, independent of the loaded history range. Label matches are supplied
     * as exact technical keys by the caller; no business tables are read. */
    default List<String> options(Option option, String text, Set<String> labelMatches, int offset, int limit) {
        throw new UnsupportedOperationException("History options are not supported");
    }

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
    /** One saved section, identified by source position (key) and its unmodified technical path.
     * No row identities, field values or current business records. Duplicate paths remain separate. */
    record SectionSummary(String key, String path, RowCounts rows, Set<SummaryNotice> notices) {
        public SectionSummary {
            Objects.requireNonNull(key,"key");Objects.requireNonNull(path,"path");Objects.requireNonNull(rows,"rows");
            notices=Set.copyOf(notices);
        }
    }
    /** Bounded list of saved field paths, without old/new values, references or raw JSON.
     * READABLE does not imply complete capture; callers must also show notices. */
    record Summary(long eventId, SummaryState state, List<String> fields, RowCounts rows,
                   Set<SummaryNotice> notices, List<SectionSummary> sections) {
        public Summary {
            Objects.requireNonNull(state,"state");Objects.requireNonNull(rows,"rows");
            fields=List.copyOf(fields);notices=Set.copyOf(notices);sections=List.copyOf(sections);
        }
        /** Compatibility for existing producers: an empty breakdown does not mean zero section changes. */
        public Summary(long eventId, SummaryState state, List<String> fields, RowCounts rows, Set<SummaryNotice> notices) {
            this(eventId,state,fields,rows,notices,List.of());
        }
    }

    enum Action { INSERT, UPDATE, DELETE }

    /** UI-independent, bounded predicates over saved event metadata. */
    enum MetadataField { RECORD, RECORD_CODE, RECORD_NAME, ENTITY_ID, USER_ID, ENTITY, TRACE_ID, ACTION, CHANGED_AT }
    enum Comparison { EQ, NE, CONTAINS, NOT_CONTAINS, STARTS_WITH, ENDS_WITH, GT, GE, LT, LE, BETWEEN, IS_NULL, IS_NOT_NULL, IN }
    sealed interface Expression permits Condition, Group { }
    record Condition(MetadataField field, Comparison comparison, List<String> values) implements Expression {
        public Condition {
            Objects.requireNonNull(field);Objects.requireNonNull(comparison);values=List.copyOf(values);
            int expected=switch(comparison){case IS_NULL,IS_NOT_NULL->0;case BETWEEN->2;case IN->-1;default->1;};
            if(expected>=0&&values.size()!=expected || comparison==Comparison.IN&&(values.isEmpty()||values.size()>100))
                throw new IllegalArgumentException("Invalid history comparison values");
            for(String value:values)if(value.length()>512)throw new IllegalArgumentException("History comparison value exceeds limit");
            if(field==MetadataField.CHANGED_AT){
                if(!Set.of(Comparison.EQ,Comparison.NE,Comparison.GT,Comparison.GE,Comparison.LT,Comparison.LE,Comparison.BETWEEN,Comparison.IS_NULL,Comparison.IS_NOT_NULL,Comparison.IN).contains(comparison))
                    throw new IllegalArgumentException("Invalid history date comparison");
                values.forEach(Instant::parse);
            }else if(Set.of(Comparison.GT,Comparison.GE,Comparison.LT,Comparison.LE,Comparison.BETWEEN).contains(comparison))
                throw new IllegalArgumentException("Ordered history comparison requires a date");
            if(field==MetadataField.ACTION)values.forEach(Action::valueOf);
        }
    }
    record Group(boolean any, List<Expression> children) implements Expression {
        public Group {children=List.copyOf(children);if(children.isEmpty()||children.size()>100)throw new IllegalArgumentException("Invalid history condition group");}
    }

    /** Conditions are ANDed, actions are ORed. A value belongs to the selected field, if any.
     * quickText searches metadata OR allowed payload fragments of the same event.
     * Time bounds are [from,to); the caller converts calendar dates in its explicit zone. */
    record Filter(Instant from, Instant to, String entity, String entityId, String userId,
                  Set<Action> actions, String recordCode, String recordName, String fieldPath,
                  String valueText, String quickText, String traceId, Expression expression) {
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
            validateExpression(expression,0,new int[]{0});
        }
        public Filter(Instant from,Instant to,String entity,String entityId,String userId,Set<Action> actions,
                String recordCode,String recordName,String fieldPath,String valueText,String quickText,String traceId){
            this(from,to,entity,entityId,userId,actions,recordCode,recordName,fieldPath,valueText,quickText,traceId,null);
        }
        public static Filter all(){return new Filter(null,null,null,null,null,Set.of(),null,null,null,null,null,null);}
    }

    private static void validateExpression(Expression expression,int depth,int[] count){
        if(expression==null)return;
        if(depth>8||++count[0]>100)throw new IllegalArgumentException("History condition tree exceeds limit");
        if(expression instanceof Group group)for(var child:group.children())validateExpression(child,depth+1,count);
    }

    /** Saved labels only. payloadAvailable means stored content exists, not that it is complete/readable. */
    record Row(long id, Instant changedAt, String changeType, String entity, String entityId,
               String userId, String traceId, Integer fieldCount, String recordCode, String recordName,
               Integer payloadVersion, boolean payloadAvailable, String operationId, String instanceId, String runId) {
        public Row(long id,Instant changedAt,String changeType,String entity,String entityId,
                   String userId,String traceId,Integer fieldCount,String recordCode,String recordName,
                   Integer payloadVersion,boolean payloadAvailable) {
            this(id,changedAt,changeType,entity,entityId,userId,traceId,fieldCount,recordCode,recordName,payloadVersion,payloadAvailable,null,null,null);
        }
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
