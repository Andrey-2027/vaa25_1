package org.ipro.telemetry.core;

import org.ipro.telemetry.api.FieldHistory.*;
import org.ipro.telemetry.api.FieldHistoryDetailsReader;

/** Bounded summary projection shares format rules with the public details reader. */
final class FieldHistorySummaries {
    private FieldHistorySummaries() { }
    static Summary unavailable(long id,SummaryState state) {
        return new Summary(id,state,java.util.List.of(),new RowCounts(null,null,null,null,null,null),
                java.util.Set.of(SummaryNotice.CAPTURE_UNKNOWN));
    }
    static Summary read(long id,Integer version,String payload) {
        return FieldHistoryDetailsReader.summarize(id,version,payload);
    }
}
