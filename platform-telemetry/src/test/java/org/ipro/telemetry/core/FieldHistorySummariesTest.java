package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.util.ArrayList;
import org.ipro.telemetry.api.FieldHistory.*;
import org.junit.jupiter.api.Test;

class FieldHistorySummariesTest {
    @Test void currentCaptureKeepsExactTotalsAndAllTruncationReasonsWithoutValues() {
        var result=FieldHistorySummaries.read(7,2,"""
                [{"field":"lines","added":201,"removed":2,"changed":3,"storedRows":200,
                  "totalRows":206,"omittedRows":6,"rowsTruncated":true,
                  "rows":[{"id":"private-id","changes":[{"field":"secret","old":"private-value",
                     "oldValue":{"kind":"MASKED","truncated":true}}]}],
                  "capture":{"added":202,"removed":2,"changed":3,"totalRows":207,"storedRows":200,
                    "omittedRows":7,"rowsTruncated":true,"omittedFields":1,"omittedSections":1,
                    "payloadTruncated":true,"recordNameTruncated":true}}]
                """);
        assertThat(result.state()).isEqualTo(SummaryState.READABLE);
        assertThat(result.fields()).containsExactly("lines");
        assertThat(result.rows()).isEqualTo(new RowCounts(202L,2L,3L,207L,200L,7L));
        assertThat(result.notices()).containsExactlyInAnyOrder(SummaryNotice.ROWS_OMITTED,SummaryNotice.FIELDS_OMITTED,
                SummaryNotice.SECTIONS_OMITTED,SummaryNotice.PAYLOAD_TRUNCATED,SummaryNotice.VALUES_TRUNCATED,
                SummaryNotice.RECORD_LABEL_TRUNCATED);
        assertThat(result.toString()).doesNotContain("private-value","private-id","secret");
        assertThatThrownBy(()->result.fields().add("other")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void legacyCountersAreNotInventedAndIntermediateRowsRemainReadable() {
        var old=FieldHistorySummaries.read(1,null,"[{\"field\":\"lines\",\"added\":2,\"removed\":1,\"changed\":3}]");
        assertThat(old.rows()).isEqualTo(new RowCounts(2L,1L,3L,6L,null,null));
        assertThat(old.notices()).containsExactly(SummaryNotice.CAPTURE_UNKNOWN);
        var intermediate=FieldHistorySummaries.read(2,null,"[{\"field\":\"lines\",\"rows\":[{\"id\":\"one\"}]}]");
        assertThat(intermediate.state()).isEqualTo(SummaryState.READABLE);
        assertThat(intermediate.rows()).isEqualTo(new RowCounts(null,null,null,null,1L,null));
        assertThat(FieldHistorySummaries.read(3,2,"[{\"field\":\"lines\",\"rows\":[{\"nameTruncated\":true}]}]").notices())
                .contains(SummaryNotice.VALUES_TRUNCATED);
    }

    @Test void missingUnreadableAndUnsupportedAreDistinct() {
        assertThat(FieldHistorySummaries.read(1,2,null).state()).isEqualTo(SummaryState.ABSENT);
        for(String bad:new String[]{"{", "{}", "null", "[1]", "[{\"old\":1}]", "[] []"})
            assertThat(FieldHistorySummaries.read(1,2,bad).state()).as(bad).isEqualTo(SummaryState.UNREADABLE);
        assertThat(FieldHistorySummaries.read(1,999,"[]").state()).isEqualTo(SummaryState.UNSUPPORTED_VERSION);
        assertThat(FieldHistorySummaries.read(1,null,"[]").state()).isEqualTo(SummaryState.READABLE);
        assertThat(FieldHistorySummaries.read(1,2,"[{\"field\":\"x\",\"capture\":{}}]").notices())
                .contains(SummaryNotice.CAPTURE_UNKNOWN);
    }

    @Test void largeSummaryHasExplicitBoundAndUnicodeSafePaths() {
        var payload=new ArrayList<String>();
        for(int i=0;i<20;i++)payload.add("{\"field\":\""+i+"x".repeat(125)+"😀long\"}");
        var summary=FieldHistorySummaries.read(1,2,"["+String.join(",",payload)+"]");
        assertThat(summary.fields()).hasSize(12).allSatisfy(field->{
            assertThat(field.length()).isLessThanOrEqualTo(128);
            assertThat(Character.isHighSurrogate(field.charAt(field.length()-2))).isFalse();
        });
        assertThat(summary.notices()).contains(SummaryNotice.SUMMARY_TRUNCATED);
    }

    @Test void countersUseLongAndOverflowIsExplicitlyUnreadable() {
        var large=FieldHistorySummaries.read(1,null,"[{\"field\":\"rows\",\"added\":3000000000,\"removed\":0,\"changed\":0}]");
        assertThat(large.rows().total()).isEqualTo(3000000000L);
        var overflow=FieldHistorySummaries.read(1,null,"[{\"field\":\"rows\",\"added\":9223372036854775807,\"removed\":1,\"changed\":0}]");
        assertThat(overflow.state()).isEqualTo(SummaryState.UNREADABLE);
    }
}
