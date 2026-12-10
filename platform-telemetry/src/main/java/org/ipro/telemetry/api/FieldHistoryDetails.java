package org.ipro.telemetry.api;

import java.util.List;
import java.util.Set;
import java.util.Objects;

/** Immutable, bounded saved-data view. READABLE never implies complete capture.
 * Keys identify source positions within this payload, including duplicate paths/row IDs.
 * Missing counters and metadata remain unknown; no current business data is consulted. */
public record FieldHistoryDetails(FieldHistory.SummaryState state, List<Field> fields,
        List<Section> sections, FieldHistory.RowCounts rows, Set<FieldHistory.SummaryNotice> notices,
        Set<ReadNotice> readNotices, Capture capture) {
    public FieldHistoryDetails {
        Objects.requireNonNull(state); Objects.requireNonNull(rows);
        fields=List.copyOf(fields); sections=List.copyOf(sections);
        notices=Set.copyOf(notices); readNotices=Set.copyOf(readNotices);
    }
    /** Null members mean not recorded; reader limits do not rewrite these saved capture facts. */
    public record Capture(Long omittedFields, Long omittedSections, Long maxRows, Long maxPayloadBytes,
            Boolean rowsTruncated, Boolean payloadTruncated, Boolean recordCodeTruncated, Boolean recordNameTruncated) { }
    public enum Kind { ABSENT, NULL, EMPTY, MASKED, UNAVAILABLE, SCALAR, REFERENCE }
    public enum ReadNotice { READ_LIMIT, UNKNOWN_VALUE_METADATA, UNKNOWN_ROW_ACTION }
    public record Reference(String type, String id, String code, String name, Boolean loaded,
            boolean codeTruncated, boolean nameTruncated) { }
    public record Value(Kind kind, String text, Reference reference, String dataType,
            boolean truncated, Long originalLength, String reason) {
        public Value {
            Objects.requireNonNull(kind);
            if(kind==Kind.ABSENT || kind==Kind.NULL || kind==Kind.MASKED || kind==Kind.UNAVAILABLE) {
                text=null; reference=null; dataType=null; originalLength=null;
            }
            if(kind==Kind.EMPTY) text="";
        }
    }
    public record Field(String key, String path, Value before, Value after) {
        public Field {Objects.requireNonNull(key);Objects.requireNonNull(path);Objects.requireNonNull(before);Objects.requireNonNull(after);}
    }
    public record Row(String key, String id, String lineNumber, String code, String name,
            FieldHistory.Action action, boolean codeTruncated, boolean nameTruncated, List<Field> changes) {
        public Row {Objects.requireNonNull(key);changes=List.copyOf(changes);}
    }
    public record Section(String key, String path, FieldHistory.RowCounts rows, List<Row> changes) {
        public Section {Objects.requireNonNull(key);Objects.requireNonNull(path);Objects.requireNonNull(rows);changes=List.copyOf(changes);}
    }
}
