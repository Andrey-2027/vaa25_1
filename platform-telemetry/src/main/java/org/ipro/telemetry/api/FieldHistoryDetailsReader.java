package org.ipro.telemetry.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import java.util.*;
import org.ipro.telemetry.api.FieldHistory.*;
import org.ipro.telemetry.api.FieldHistoryDetails.*;

/** Pure reader of saved history. No persistence, metadata lookup or business entity access. */
public final class FieldHistoryDetailsReader {
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(1024*1024).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
    private static final RowCounts UNKNOWN=new RowCounts(null,null,null,null,null,null);
    private static final int MAX_FIELDS=12, MAX_PATH=128, MAX_SUMMARY_SECTIONS=12;
    private static final int ROW_LIMIT=200, FIELD_LIMIT=2000, SECTION_LIMIT=200, TEXT_LIMIT=65536;
    private FieldHistoryDetailsReader() { }

    public static FieldHistoryDetails read(Details saved) {
        Objects.requireNonNull(saved,"saved");
        return read(saved.row().payloadVersion(),saved.payload());
    }

    /** null version denotes legacy/intermediate array data, not an invented version. */
    public static FieldHistoryDetails read(Integer version,String payload) {
        var fields=new ArrayList<Field>();var sections=new ArrayList<Section>();var budget=new Budget();
        if(payload==null || payload.isBlank() || version!=null&&version!=2 || payload.length()>1024*1024) {
            Summary summary=summarize(0,version,payload);
            return new FieldHistoryDetails(summary.state(),fields,sections,summary.rows(),captureNotices(summary),budget.notices,null);
        }
        try {
            JsonNode root=JSON.readTree(payload);
            Summary summary=summarize(0,version,payload,root);
            if(summary.state()!=SummaryState.READABLE)
                return new FieldHistoryDetails(summary.state(),fields,sections,summary.rows(),captureNotices(summary),budget.notices,null);
            int index=0;
            for(JsonNode item:root) {
                String key="item:"+index++;String path=bounded(text(item.get("field")),512,budget);
                if(item.has("rows")||item.has("added")||item.has("removed")||item.has("changed")) {
                    if(sections.size()>=SECTION_LIMIT){budget.limit();continue;}
                    var rows=new ArrayList<FieldHistoryDetails.Row>();JsonNode entries=item.get("rows");
                    if(entries!=null && !entries.isArray())throw new IllegalArgumentException("Invalid rows");
                    if(entries!=null){int rowIndex=0;for(JsonNode row:entries){
                        String rowKey=key+"/row:"+rowIndex++;
                        if(!row.isObject())throw new IllegalArgumentException("Invalid row");
                        if(budget.rows++>=ROW_LIMIT){budget.limit();continue;}
                        Action action=null;String raw=text(row.get("action"));
                        if(raw!=null)try{action=Action.valueOf(raw);}catch(IllegalArgumentException unknown){budget.notices.add(ReadNotice.UNKNOWN_ROW_ACTION);}
                        else budget.notices.add(ReadNotice.UNKNOWN_ROW_ACTION);
                        var changes=new ArrayList<Field>();JsonNode list=row.get("changes");
                        if(list!=null && !list.isArray())throw new IllegalArgumentException("Invalid changes");
                        if(list!=null){int fieldIndex=0;for(JsonNode change:list){
                            String fieldKey=rowKey+"/field:"+fieldIndex++;
                            requireField(change);
                            if(budget.fields++>=FIELD_LIMIT){budget.limit();continue;}
                            changes.add(field(fieldKey,path+"."+bounded(text(change.get("field")),512,budget),change,budget));
                        }}
                        rows.add(new FieldHistoryDetails.Row(rowKey,bounded(scalar(row.get("id")),512,budget),
                            bounded(scalar(row.get("lineNumber")),512,budget),bounded(text(row.get("code")),TEXT_LIMIT,budget),
                            bounded(text(row.get("name")),TEXT_LIMIT,budget),action,row.path("codeTruncated").asBoolean(false),
                            row.path("nameTruncated").asBoolean(false),changes));
                    }}
                    sections.add(new Section(key,path,sectionCounts(item),rows));
                } else {
                    if(budget.fields++>=FIELD_LIMIT){budget.limit();continue;}
                    fields.add(field(key,path,item,budget));
                }
            }
            return new FieldHistoryDetails(summary.state(),fields,sections,summary.rows(),captureNotices(summary),budget.notices,capture(root));
        } catch(com.fasterxml.jackson.core.JsonProcessingException|IllegalArgumentException invalid) {
            return new FieldHistoryDetails(SummaryState.UNREADABLE,List.of(),List.of(),UNKNOWN,
                    Set.of(SummaryNotice.CAPTURE_UNKNOWN),Set.of(),null);
        }
    }
    private static Set<SummaryNotice> captureNotices(Summary summary){
        var notices=EnumSet.noneOf(SummaryNotice.class);notices.addAll(summary.notices());
        notices.remove(SummaryNotice.SUMMARY_TRUNCATED);return notices;
    }
    private static Capture capture(JsonNode root){
        for(JsonNode item:root)if(item.has("capture")){
            JsonNode c=item.get("capture");
            return new Capture(number(c,"omittedFields"),number(c,"omittedSections"),number(c,"maxRows"),number(c,"maxPayloadBytes"),
                bool(c,"rowsTruncated"),bool(c,"payloadTruncated"),bool(c,"recordCodeTruncated"),bool(c,"recordNameTruncated"));
        }
        return null;
    }
    private static Boolean bool(JsonNode node,String key){return node.path(key).isBoolean()?node.path(key).booleanValue():null;}
    private static void requireField(JsonNode node){
        if(!node.isObject()||text(node.get("field"))==null||text(node.get("field")).isBlank())
            throw new IllegalArgumentException("Invalid field");
    }
    private static Field field(String key,String path,JsonNode node,Budget budget){
        return new Field(key,path,value(node,"old",budget),value(node,"new",budget));
    }
    private static Value value(JsonNode node,String side,Budget budget){
        JsonNode meta=node.get(side+"Value"),raw=node.get(side),ref=node.get(side+"Reference");
        String display=scalar(raw);Kind kind;String reason=null;
        if(meta!=null){
            try{kind=Kind.valueOf(Objects.requireNonNull(text(meta.get("kind"))));}
            catch(IllegalArgumentException|NullPointerException unknown){kind=Kind.UNAVAILABLE;reason="UNKNOWN_KIND";budget.notices.add(ReadNotice.UNKNOWN_VALUE_METADATA);}
        } else if("***".equals(display))kind=Kind.MASKED;
        else if(!node.has(side) && ref==null){kind=Kind.UNAVAILABLE;reason="NOT_RECORDED";}
        else if(ref!=null && ref.isObject())kind=Kind.REFERENCE;
        else if(raw==null||raw.isNull())kind=Kind.NULL;
        else if(display==null){kind=Kind.UNAVAILABLE;reason="UNSUPPORTED_VALUE";}
        else kind=display.isEmpty()?Kind.EMPTY:Kind.SCALAR;
        if((kind==Kind.SCALAR||kind==Kind.EMPTY)&&raw!=null&&!raw.isNull()&&display==null){
            kind=Kind.UNAVAILABLE;reason="UNSUPPORTED_VALUE";
        }
        boolean truncated=meta!=null&&meta.path("truncated").asBoolean(false);
        if(kind!=Kind.SCALAR&&kind!=Kind.EMPTY&&kind!=Kind.REFERENCE)
            return new Value(kind,null,null,null,truncated,null,reason!=null?reason:
                kind==Kind.UNAVAILABLE&&meta!=null?bounded(text(meta.get("reason")),512,budget):null);
        Reference reference=null;
        if(ref!=null && ref.isObject()){
            reference=new Reference(bounded(text(ref.get("type")),512,budget),bounded(scalar(ref.get("id")),512,budget),
                bounded(text(ref.get("code")),TEXT_LIMIT,budget),bounded(text(ref.get("name")),TEXT_LIMIT,budget),
                ref.path("loaded").isBoolean()?ref.path("loaded").booleanValue():null,
                ref.path("codeTruncated").asBoolean(false),ref.path("nameTruncated").asBoolean(false));
            truncated|=reference.codeTruncated()||reference.nameTruncated();
        }
        truncated|=display!=null&&display.length()>TEXT_LIMIT;
        return new Value(kind,bounded(display,TEXT_LIMIT,budget),reference,meta==null?null:bounded(text(meta.get("type")),512,budget),
                truncated,meta==null?null:number(meta,"originalLength"),null);
    }
    private static RowCounts sectionCounts(JsonNode item){
        Long a=number(item,"added"),r=number(item,"removed"),c=number(item,"changed"),total=number(item,"totalRows"),stored=number(item,"storedRows");
        if(total==null&&a!=null&&r!=null&&c!=null)try{total=Math.addExact(Math.addExact(a,r),c);}catch(ArithmeticException ignored){ }
        if(stored==null&&item.path("rows").isArray())stored=(long)item.path("rows").size();
        Long omitted=number(item,"omittedRows");if(omitted==null&&total!=null&&stored!=null&&total>=stored)omitted=total-stored;
        return new RowCounts(a,r,c,total,stored,omitted);
    }
    private static String text(JsonNode node){return node!=null&&node.isTextual()?node.textValue():null;}
    private static String scalar(JsonNode node){
        if(node==null||node.isNull())return null;
        if(node.isNumber()){var n=node.decimalValue(); if(Math.abs((long)n.scale())>TEXT_LIMIT || n.precision()+(long)Math.max(0,-n.scale())>TEXT_LIMIT)return null;return n.toPlainString();}
        return node.isTextual()||node.isBoolean()?node.asText():null;
    }
    private static String bounded(String value,int limit,Budget budget){
        if(value==null||value.length()<=limit)return value;
        budget.limit();int end=limit-1;if(Character.isHighSurrogate(value.charAt(end-1)))end--;
        return value.substring(0,end)+"…";
    }
    private static final class Budget {
        int fields,rows;final Set<ReadNotice> notices=EnumSet.noneOf(ReadNotice.class);
        void limit(){notices.add(ReadNotice.READ_LIMIT);}
    }
    static Summary unavailable(long id,SummaryState state) {
        return new Summary(id,state,List.of(),UNKNOWN,java.util.Set.of(SummaryNotice.CAPTURE_UNKNOWN));
    }

    /** Bounded list projection using the same format validation and capture counters as read(). */
    public static Summary summarize(long id,Integer version,String payload) {
        return summarize(id,version,payload,null);
    }
    private static Summary summarize(long id,Integer version,String payload,JsonNode knownRoot) {
        if(payload==null || payload.isBlank())return unavailable(id,SummaryState.ABSENT);
        if(version!=null && version!=2)return unavailable(id,SummaryState.UNSUPPORTED_VERSION);
        // New captures are <=256 KiB. Bound parsing of legacy/untrusted content too.
        if(payload.length()>1024*1024)return unavailable(id,SummaryState.UNREADABLE);
        try {
            JsonNode root=knownRoot!=null?knownRoot:JSON.readTree(payload);
            if(root==null || !root.isArray())return unavailable(id,SummaryState.UNREADABLE);
            var fields=new LinkedHashSet<String>();var notices=EnumSet.noneOf(SummaryNotice.class);
            var sections=new ArrayList<SectionSummary>();int itemIndex=0;
            JsonNode capture=null;long added=0,removed=0,changed=0,total=0,stored=0;
            boolean countersKnown=true,storedKnown=true;
            for(JsonNode item:root) {
                String key="item:"+itemIndex++;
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
                    var sectionNotices=EnumSet.noneOf(SummaryNotice.class);flags(item,sectionNotices);
                    RowCounts sectionRows=sectionCounts(item);
                    if(sectionRows.added()==null || sectionRows.removed()==null || sectionRows.changed()==null
                            || sectionRows.total()==null || sectionRows.stored()==null || sectionRows.omitted()==null)
                        sectionNotices.add(SummaryNotice.CAPTURE_UNKNOWN);
                    String sectionPath=item.path("field").textValue();
                    // Never clip an identity into a different/ambiguous section key.
                    boolean keepSection=sections.size()<MAX_SUMMARY_SECTIONS && sectionPath.length()<=512;
                    if(!keepSection)notices.add(SummaryNotice.SUMMARY_TRUNCATED);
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
                        flags(row,sectionNotices);
                        if(row.path("changes").isArray())for(JsonNode change:row.path("changes")){
                            flags(change,notices);flags(change,sectionNotices);
                        }
                    }
                    if(keepSection)sections.add(new SectionSummary(key,sectionPath,sectionRows,sectionNotices));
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
            return new Summary(id,SummaryState.READABLE,new ArrayList<>(fields),counts,notices,sections);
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
