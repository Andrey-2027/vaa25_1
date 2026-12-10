package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import java.util.stream.Stream;
import com.fasterxml.jackson.databind.*;
import org.ipro.telemetry.api.*;
import org.ipro.telemetry.api.FieldHistoryDetails.*;
import org.junit.jupiter.api.Test;

class FieldHistoryDetailsReaderTest {
    private static FieldHistoryDetails read(String payload){return FieldHistoryDetailsReader.read(2,payload);}
    @Test void captureFactsAndSavedValueLengthsAreRetained(){
        var d=read("""
           [{"field":"name","new":"cut","newValue":{"kind":"SCALAR","truncated":true,"originalLength":150},
             "capture":{"omittedFields":7,"omittedSections":2,"maxRows":200,"maxPayloadBytes":262144,
                        "rowsTruncated":true,"payloadTruncated":true,"recordNameTruncated":true}}]
           """);
        assertThat(d.capture().omittedFields()).isEqualTo(7);
        assertThat(d.capture().omittedSections()).isEqualTo(2);
        assertThat(d.capture().recordCodeTruncated()).isNull();
        assertThat(d.capture().recordNameTruncated()).isTrue();
        assertThat(d.fields().getFirst().after().originalLength()).isEqualTo(150);
        assertThat(d.fields().getFirst().after().truncated()).isTrue();
    }
    @Test void typedValuesDoNotLeakMaskedOrAbsentValuesAndReferences(){
        var d=read("""
            [{"field":"secret","old":"hidden","oldValue":{"kind":"MASKED"},"oldReference":{"id":"hidden-id","name":"hidden-name"},
              "new":"hidden-new","newValue":{"kind":"ABSENT"}},
             {"field":"nullable","old":null,"new":"","oldValue":{"kind":"NULL"},"newValue":{"kind":"EMPTY"}},
             {"field":"future","new":"hidden-future","newValue":{"kind":"FUTURE"}},
             {"field":"unloaded","new":"hidden-unloaded","newValue":{"kind":"UNAVAILABLE","reason":"UNFETCHED"}}]
            """);
        assertThat(d.state()).isEqualTo(FieldHistory.SummaryState.READABLE);
        assertThat(d.fields().get(0).before().kind()).isEqualTo(Kind.MASKED);
        assertThat(d.fields().get(0).after().kind()).isEqualTo(Kind.ABSENT);
        assertThat(d.fields().get(1).before().kind()).isEqualTo(Kind.NULL);
        assertThat(d.fields().get(1).after().kind()).isEqualTo(Kind.EMPTY);
        assertThat(d.fields().get(1).after().text()).isEmpty();
        assertThat(d.fields().get(2).after().kind()).isEqualTo(Kind.UNAVAILABLE);
        assertThat(d.readNotices()).contains(ReadNotice.UNKNOWN_VALUE_METADATA);
        assertThat(d.toString()).doesNotContain("hidden");
    }
    @Test void legacyAndIntermediateDataRetainAvailableInformationWithoutInventingActions(){
        var d=FieldHistoryDetailsReader.read(null,"""
          [{"field":"number","old":2.50,"new":1e3},{"field":"absent"},
           {"field":"Rows","added":3,"removed":1,"changed":2,"rows":[{"id":"7","name":"Historic","changes":[
             {"field":"product","oldReference":{"id":"9","name":"Saved name","loaded":false},"new":"***"}]}]}]
          """);
        assertThat(d.fields().get(0).before().text()).isEqualTo("2.50");
        assertThat(d.fields().get(0).after().text()).isEqualTo("1000");
        assertThat(d.fields().get(1).before().kind()).isEqualTo(Kind.UNAVAILABLE);
        var section=d.sections().getFirst();assertThat(section.rows().total()).isEqualTo(6);
        assertThat(section.rows().stored()).isEqualTo(1);assertThat(section.rows().omitted()).isEqualTo(5);
        var row=section.changes().getFirst();assertThat(row.action()).isNull();assertThat(row.name()).isEqualTo("Historic");
        assertThat(row.changes().getFirst().path()).isEqualTo("Rows.product");
        assertThat(row.changes().getFirst().before().reference().id()).isEqualTo("9");
        assertThat(row.changes().getFirst().after().kind()).isEqualTo(Kind.MASKED);
    }
    @Test void capturedTotalsSurviveReadLimitsAndDuplicateIdsRemainDistinct(){
        var rows=new ArrayList<String>();
        for(int i=0;i<205;i++)rows.add("{\"id\":\"same\",\"action\":\"INSERT\",\"changes\":[{\"field\":\"v\",\"new\":\"x\"}]}");
        var d=read("[{\"field\":\"Rows\",\"added\":205,\"removed\":0,\"changed\":0,\"rows\":["+String.join(",",rows)+"]}]");
        assertThat(d.rows().total()).isEqualTo(205);assertThat(d.sections().getFirst().changes()).hasSize(200);
        assertThat(d.sections().getFirst().changes().stream().map(Row::key).distinct().count()).isEqualTo(200);
        assertThat(d.readNotices()).contains(ReadNotice.READ_LIMIT);
        assertThatThrownBy(()->d.sections().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(()->d.sections().getFirst().changes().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(()->d.sections().getFirst().changes().getFirst().changes().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
    @Test void summaryProjectionLimitDoesNotClaimIncompleteDetails(){
        var fields=new ArrayList<String>();for(int i=0;i<20;i++)fields.add("{\"field\":\"f"+i+"\",\"new\":\"v\"}");
        String payload="["+String.join(",",fields)+"]";
        assertThat(read(payload).fields()).hasSize(20);
        assertThat(read(payload).notices()).doesNotContain(FieldHistory.SummaryNotice.SUMMARY_TRUNCATED);
        assertThat(FieldHistoryDetailsReader.summarize(1,2,payload).notices()).contains(FieldHistory.SummaryNotice.SUMMARY_TRUNCATED);
    }
    @Test void fieldAndSectionBudgetsAreGlobalAndMarked(){
        var fields=new ArrayList<String>();for(int i=0;i<2100;i++)fields.add("{\"field\":\"v\",\"new\":\"x\"}");
        var d=read("["+String.join(",",fields)+"]");assertThat(d.fields()).hasSize(2000);
        assertThat(d.fields().stream().map(Field::key).distinct().count()).isEqualTo(2000);
        assertThat(d.readNotices()).contains(ReadNotice.READ_LIMIT);
        var sections=new ArrayList<String>();for(int i=0;i<201;i++)sections.add("{\"field\":\"r\",\"added\":0}");
        assertThat(read("["+String.join(",",sections)+"]").sections()).hasSize(200);
    }
    @Test void unreadableAbsentAndUnknownVersionAreDistinctAndBounded(){
        assertThat(read(null).state()).isEqualTo(FieldHistory.SummaryState.ABSENT);
        assertThat(FieldHistoryDetailsReader.read(99,"[]").state()).isEqualTo(FieldHistory.SummaryState.UNSUPPORTED_VERSION);
        for(String bad:new String[]{"{}","null","[] []","[1]","[{\"field\":\"x\",\"rows\":{}}]","[{\"field\":\"x\",\"rows\":[0]}]","x".repeat(1024*1024+1)})
            assertThat(read(bad).state()).as(bad.substring(0,Math.min(50,bad.length()))).isEqualTo(FieldHistory.SummaryState.UNREADABLE);
        assertThat(read("[{\"field\":\"n\",\"new\":1e999999999}]").fields().getFirst().after().kind()).isEqualTo(Kind.UNAVAILABLE);
    }
    @Test void valueTruncationIsSeparateFromCaptureCompletenessAndUnicodeSafe(){
        var d=read("[{\"field\":\"v\",\"new\":\""+"a".repeat(65534)+"😀tail\",\"newValue\":{\"kind\":\"SCALAR\",\"originalLength\":70000}}]");
        var v=d.fields().getFirst().after();assertThat(v.truncated()).isTrue();assertThat(v.originalLength()).isEqualTo(70000);
        assertThat(v.text().length()).isLessThanOrEqualTo(65536);
        assertThat(Character.isHighSurrogate(v.text().charAt(v.text().length()-2))).isFalse();
        assertThat(d.readNotices()).contains(ReadNotice.READ_LIMIT);
        assertThat(d.notices()).contains(FieldHistory.SummaryNotice.CAPTURE_UNKNOWN);
    }
    @Test void allSharedCorpusPayloadsPreserveSearchableValuesWithoutSearchingMetadata() throws Exception {
        var json=new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
        var corpus=json.readTree(getClass().getResourceAsStream("/history-search-cases.json"));
        for(var it=corpus.path("payloads").fields();it.hasNext();){
            var entry=it.next();String payload=json.writeValueAsString(entry.getValue());
            var d=FieldHistoryDetailsReader.read(null,payload);
            assertThat(d.state()).as(entry.getKey()).isEqualTo(FieldHistory.SummaryState.READABLE);
            var actual=new ArrayList<String>();
            Stream.concat(d.fields().stream(),d.sections().stream().flatMap(s->s.changes().stream()).flatMap(r->r.changes().stream()))
                .flatMap(f->Stream.of(f.before(),f.after())).forEach(v->{
                    if(v.text()!=null)actual.add(v.text());if(v.reference()!=null){
                        for(String s:Arrays.asList(v.reference().id(),v.reference().code(),v.reference().name()))if(s!=null)actual.add(s);
                    }
                });
            for(var f:FieldAuditSearchValues.extract(payload))if(f.path()!=null&&f.text()!=null)
                assertThat(actual).as(entry.getKey()+":"+f).contains(f.text());
            assertThat(FieldHistoryDetailsReader.summarize(1,null,payload)).isEqualTo(FieldHistorySummaries.read(1,null,payload));
        }
        // Every one of the shared 56 search cases remains covered by FieldAuditSearchValuesTest.
    }
}
