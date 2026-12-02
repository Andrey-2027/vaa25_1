package org.ipro.telemetry.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import org.ipro.telemetry.api.FieldHistory.*;

/** Saved-data-only projection. Neither values nor arbitrary JSON metadata leave this reader. */
final class FieldHistorySummaries {
    private static final ObjectMapper JSON=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final RowCounts UNKNOWN=new RowCounts(null,null,null,null,null,null);
    private static final int MAX_FIELDS=12, MAX_PATH=128;
    private FieldHistorySummaries() { }

    static Summary unavailable(long id,SummaryState state) {
        return new Summary(id,state,List.of(),UNKNOWN,java.util.Set.of(SummaryNotice.CAPTURE_UNKNOWN));
    }

    static Summary read(long id,Integer version,String payload) {
        if(payload==null || payload.isBlank())return unavailable(id,SummaryState.ABSENT);
        if(version!=null && version!=2)return unavailable(id,SummaryState.UNSUPPORTED_VERSION);
        // New captures are <=256 KiB. Bound parsing of legacy/untrusted content too.
        if(payload.length()>1024*1024)return unavailable(id,SummaryState.UNREADABLE);
        try {
            JsonNode root=JSON.readTree(payload);
            if(root==null || !root.isArray())return unavailable(id,SummaryState.UNREADABLE);
            var fields=new LinkedHashSet<String>();var notices=EnumSet.noneOf(SummaryNotice.class);
            JsonNode capture=null;long added=0,removed=0,changed=0,total=0,stored=0;
            boolean countersKnown=true,storedKnown=true;
            for(JsonNode item:root) {
                if(!item.isObject() || !item.path("field").isTextual() || item.path("field").textValue().isBlank())
                    return unavailable(id,SummaryState.UNREADABLE);
                String field=item.path("field").textValue();
                if(fields.size()<MAX_FIELDS) {
                    if(field.length()>MAX_PATH){field=clip(field);notices.add(SummaryNotice.SUMMARY_TRUNCATED);}
                    fields.add(field);
                } else if(!fields.contains(field))notices.add(SummaryNotice.SUMMARY_TRUNCATED);
                if(item.has("capture")) {
                    if(capture!=null || !item.path("capture").isObject())return unavailable(id,SummaryState.UNREADABLE);
                    capture=item.path("capture");
                }
                flags(item,notices);
                if(item.has("rows") || item.has("added") || item.has("removed") || item.has("changed")) {
                    Long a=number(item,"added"),r=number(item,"removed"),c=number(item,"changed");
                    if(a==null || r==null || c==null)countersKnown=false;
                    else {added=Math.addExact(added,a);removed=Math.addExact(removed,r);changed=Math.addExact(changed,c);}
                    Long t=number(item,"totalRows");
                    if(t==null && a!=null && r!=null && c!=null)t=Math.addExact(Math.addExact(a,r),c);
                    if(t==null)countersKnown=false;else total=Math.addExact(total,t);
                    Long s=number(item,"storedRows");
                    if(s==null && item.path("rows").isArray())s=(long)item.path("rows").size();
                    if(s==null)storedKnown=false;else stored=Math.addExact(stored,s);
                    if(item.path("rows").isArray())for(JsonNode row:item.path("rows")) {
                        flags(row,notices);
                        if(row.path("changes").isArray())for(JsonNode change:row.path("changes"))flags(change,notices);
                    }
                }
            }
            RowCounts counts;
            if(capture!=null) {
                flags(capture,notices);
                counts=new RowCounts(number(capture,"added"),number(capture,"removed"),number(capture,"changed"),
                        number(capture,"totalRows"),number(capture,"storedRows"),number(capture,"omittedRows"));
                if(counts.added()==null || counts.removed()==null || counts.changed()==null || counts.total()==null
                        || counts.stored()==null || counts.omitted()==null || !capture.path("rowsTruncated").isBoolean()
                        || !capture.path("payloadTruncated").isBoolean() || number(capture,"omittedFields")==null
                        || number(capture,"omittedSections")==null)notices.add(SummaryNotice.CAPTURE_UNKNOWN);
            } else {
                notices.add(SummaryNotice.CAPTURE_UNKNOWN);
                counts=new RowCounts(countersKnown?added:null,countersKnown?removed:null,countersKnown?changed:null,
                        countersKnown?total:null,storedKnown?stored:null,
                        countersKnown && storedKnown && total>=stored?total-stored:null);
            }
            if(counts.omitted()!=null && counts.omitted()>0)notices.add(SummaryNotice.ROWS_OMITTED);
            return new Summary(id,SummaryState.READABLE,new ArrayList<>(fields),counts,notices);
        } catch(com.fasterxml.jackson.core.JsonProcessingException | ArithmeticException invalid) {
            return unavailable(id,SummaryState.UNREADABLE);
        }
    }

    private static void flags(JsonNode node,EnumSet<SummaryNotice> notices) {
        if(node.path("codeTruncated").asBoolean(false) || node.path("nameTruncated").asBoolean(false))
            notices.add(SummaryNotice.VALUES_TRUNCATED);
        if(node.path("rowsTruncated").asBoolean(false) || positive(node,"omittedRows"))notices.add(SummaryNotice.ROWS_OMITTED);
        if(positive(node,"omittedFields"))notices.add(SummaryNotice.FIELDS_OMITTED);
        if(positive(node,"omittedSections"))notices.add(SummaryNotice.SECTIONS_OMITTED);
        if(node.path("payloadTruncated").asBoolean(false))notices.add(SummaryNotice.PAYLOAD_TRUNCATED);
        if(node.path("recordCodeTruncated").asBoolean(false) || node.path("recordNameTruncated").asBoolean(false))
            notices.add(SummaryNotice.RECORD_LABEL_TRUNCATED);
        for(String side:List.of("old","new")) {
            if(node.path(side+"Value").path("truncated").asBoolean(false)
                    || node.path(side+"Reference").path("codeTruncated").asBoolean(false)
                    || node.path(side+"Reference").path("nameTruncated").asBoolean(false))notices.add(SummaryNotice.VALUES_TRUNCATED);
        }
    }
    private static boolean positive(JsonNode node,String key){Long n=number(node,key);return n!=null && n>0;}
    private static Long number(JsonNode node,String key) {
        JsonNode value=node.get(key);
        return value!=null && value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>=0?value.longValue():null;
    }
    private static String clip(String value) {
        int end=MAX_PATH-1;if(Character.isHighSurrogate(value.charAt(end-1)))end--;
        return value.substring(0,end)+"…";
    }
}
