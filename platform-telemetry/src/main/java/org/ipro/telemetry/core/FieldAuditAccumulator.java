package org.ipro.telemetry.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.ipro.telemetry.api.FieldChangeRecord;
import org.ipro.telemetry.api.UserContext;
import org.slf4j.MDC;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Накопитель изменений одной записи в рамках операции: одна строка
 * {@code entity_change_log} на факт изменения записи (INSERT/UPDATE/DELETE).
 * <p>
 * Скалярные поля сворачиваются по имени: первое старое и последнее новое; изменения строк
 * табличных частей (row-level Pre*Event) агрегируются в сводки по имени
 * класса строки: {@code {"field":"ReceivingDocumentItem","added":2,"removed":1,"changed":0}}.
 * <p>
 * При merge-событиях за операцию (например, delete(): сначала удаление строк
 * replaceAll, потом шапки) записи схлопываются по ключу (entity, entityId);
 * тип DELETE родителя имеет приоритет над INSERT/UPDATE. Строки разделов сворачиваются
 * по ID: INSERT+UPDATE остаётся INSERT, UPDATE+DELETE становится DELETE,
 * INSERT+DELETE не даёт итоговой строки или счётчика.
 */
final class FieldAuditAccumulator {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final int MAX_DETAILED_ROWS=200;
    static final int MAX_PAYLOAD_BYTES=256*1024;

    private final String entity;
    private final String entityId;
    private final Instant changedAt;
    private final String userId;
    private final String traceId;
    private final FieldAuditCorrelation correlation;
    private record Scalar(FieldChange change, FieldAuditLabels.Reference oldReference, FieldAuditLabels.Reference newReference,
                          Map<String,Object> oldValue,Map<String,Object> newValue) { }
    private final Map<String,Scalar> scalars = new LinkedHashMap<>();
    private static final class Section {
        // Legacy producers without row IDs keep their original counters.
        final int[] counts = new int[3];
        final Map<String,Row> rows = new LinkedHashMap<>();
        boolean isEmpty(){return counts[0]+counts[1]+counts[2]==0 && rows.values().stream().allMatch(row->row.action==null);}
    }
    private static final class Row {
        String action;
        boolean detailed;
        final Map<String,Object> header=new LinkedHashMap<>();
        final Map<String,Object> before=new LinkedHashMap<>();
        final Map<String,Map<String,Object>> changes=new LinkedHashMap<>();

        @SuppressWarnings("unchecked")
        void merge(String incoming,Map<String,Object> row,Map<String,Object> oldHeader) {
            String previous=action;
            if(!detailed){action="DELETE".equals(incoming)&&"INSERT".equals(previous)?null:
                    "INSERT".equals(previous)&&!"DELETE".equals(incoming)?"INSERT":
                    "DELETE".equals(previous)&&"INSERT".equals(incoming)?"UPDATE":incoming;return;}
            if(action==null){before.clear();for(String key:List.of("lineNumber","code","name","codeTruncated","nameTruncated"))before.put(key,oldHeader.get(key));changes.clear();}
            for(String key:List.of("id","lineNumber","code","name","codeTruncated","nameTruncated"))header.put(key,row.get(key));
            for(var change:(List<Map<String,Object>>)row.get("changes")) {
                String field=(String)change.get("field");
                var merged=new LinkedHashMap<>(change);
                var first=changes.get(field);
                if(first!=null)copySide(merged,first,"old");
                else if("INSERT".equals(previous)) {
                    merged.put("old","***".equals(change.get("old"))?"***":null);merged.remove("oldReference");
                    if(merged.containsKey("oldValue"))merged.put("oldValue",absent());
                }
                changes.put(field,merged);
            }
            if("DELETE".equals(incoming)) {
                if("INSERT".equals(previous)){action=null;changes.clear();header.clear();before.clear();return;}
                action="DELETE";
                for(var change:changes.values()){change.put("new", "***".equals(change.get("new"))?"***":null);change.remove("newReference");if(change.containsKey("newValue"))change.put("newValue",absent());}
                for(String key:List.of("lineNumber","code","name","codeTruncated","nameTruncated"))header.put(key,before.get(key));
            } else if("INSERT".equals(previous))action="INSERT";
            else if("DELETE".equals(previous)&&"INSERT".equals(incoming))action="UPDATE";
            else action=incoming;
        }
        Map<String,Object> json(){
            var result=new LinkedHashMap<>(header);result.put("action",action);result.put("changes",new ArrayList<>(changes.values()));return result;
        }
    }
    private final Map<String, Section> sections = new LinkedHashMap<>();
    private String changeType;
    private String recordCode;
    private String recordName;
    private boolean recordCodeTruncated,recordNameTruncated;
    private int detailedRows;

    FieldAuditAccumulator(String entity, String entityId) {
        this(entity, entityId, FieldAuditCorrelation.capture(SqlTimingBridge.currentOperation()));
    }

    FieldAuditAccumulator(String entity, String entityId, FieldAuditCorrelation correlation) {
        this.entity = entity;
        this.entityId = entityId;
        this.changedAt = Instant.now();
        this.userId = resolveUser();
        this.correlation = correlation;
        this.traceId = correlation == null ? MDC.get(MdcKeys.TRACE_ID) : correlation.traceId();
    }

    /**
     * user_id строки аудита. Обычно — MDC USER, который операция положила при
     * beginFrame. НО: flush сущности в UI-потоке происходит при КОММИТЕ
     * транзакции — уже после завершения операции и очистки MDC (clearMdc),
     * поэтому здесь фолбэк на security-контекст текущего потока
     * (SecurityContextHolder на потоке коммита ещё жив; без него — "system").
     */
    private static String resolveUser() {
        String user = MDC.get(MdcKeys.USER);
        if (user != null && !user.isBlank()) {
            return user;
        }
        try {
            return UserContext.defaultInstance().currentUsername();
        } catch (RuntimeException e) {
            return null;
        }
    }

    void setType(String type) {
        if (changeType == null || "DELETE".equals(type)) {
            changeType = type;
        }
    }

    void addScalar(FieldChange change) {
        addScalar(change,null,null);
    }

    void addScalar(FieldChange change,FieldAuditLabels.Reference oldReference,FieldAuditLabels.Reference newReference) {
        addScalar(change,oldReference,newReference,null,null);
    }

    void addScalar(FieldChange change,FieldAuditLabels.Reference oldReference,FieldAuditLabels.Reference newReference,
                   Map<String,Object> oldValue,Map<String,Object> newValue) {
        Scalar previous=scalars.get(change.field());
        scalars.put(change.field(),previous==null?new Scalar(change,oldReference,newReference,oldValue,newValue):
                new Scalar(new FieldChange(change.field(),previous.change().oldValue(),change.newValue()),previous.oldReference(),newReference,previous.oldValue(),newValue));
    }

    void label(FieldAuditLabels.Label label,boolean authoritative) {
        if(authoritative||label.code()!=null){recordCode=label.code();recordCodeTruncated=label.codeTruncated();}
        if(authoritative||label.name()!=null){recordName=label.name();recordNameTruncated=label.nameTruncated();}
    }

    void addSection(String field, String op) {
        addSection(field,op,null);
    }

    void addSection(String field, String op, Map<String,Object> row) {
        addSection(field,op,row,row);
    }

    void addSection(String field, String op, Map<String,Object> row,Map<String,Object> oldHeader) {
        Section section = sections.computeIfAbsent(field, k -> new Section());
        if(row!=null && row.get("id")!=null) {
            Row captured=section.rows.computeIfAbsent((String)row.get("id"),key->new Row());
            if(captured.action==null){captured.detailed=detailedRows<MAX_DETAILED_ROWS;if(captured.detailed)detailedRows++;}
            captured.merge(op,row,oldHeader);
            if(captured.action==null&&captured.detailed){detailedRows--;captured.detailed=false;}
            return;
        }
        int[] counts = section.counts;
        switch (op) {
            case "INSERT" -> counts[0]++;
            case "DELETE" -> counts[1]++;
            case "UPDATE" -> counts[2]++;
            default -> {
            }
        }
    }

    boolean isEmpty() {
        return scalars.isEmpty() && sections.values().stream().allMatch(Section::isEmpty);
    }

    /** Строка для персиста: payload — JSON-массив, fieldCount — число элементов. */
    FieldChangeRecord toRecord() {
        int scalarLimit=scalars.size(),sectionLimit=sections.size();
        List<Map<String,Object>> items=compose(scalarLimit,0,sectionLimit);
        // Scalar-only pathological schemas are bounded too; all omissions remain explicit.
        while(bytes(items)>MAX_PAYLOAD_BYTES && scalarLimit>(sectionLimit==0?1:0))items=compose(--scalarLimit,0,sectionLimit);
        while(bytes(items)>MAX_PAYLOAD_BYTES && sectionLimit>1)items=compose(scalarLimit,0,--sectionLimit);
        int low=0,high=detailedRows;
        while(low<high){int candidate=(low+high+1)/2;var attempt=compose(scalarLimit,candidate,sectionLimit);
            if(bytes(attempt)<=MAX_PAYLOAD_BYTES)low=candidate;else high=candidate-1;}
        items=compose(scalarLimit,low,sectionLimit);
        String payload=toJson(items);
        if(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>MAX_PAYLOAD_BYTES)throw new IllegalStateException("Field audit summary exceeds payload limit");
        return new FieldChangeRecord(changedAt,changeType,entity,entityId,userId,traceId,items.size(),payload,recordCode,recordName,
                FieldChangeRecord.CURRENT_PAYLOAD_VERSION, correlation == null ? null : correlation.operationId(),
                correlation == null ? null : correlation.instanceId(), correlation == null ? null : correlation.runId());
    }

    private List<Map<String,Object>> compose(int scalarLimit,int rowLimit,int sectionLimit) {
        List<Map<String, Object>> items = new ArrayList<>();
        int fieldIndex=0,storedRows=0,totalRows=0,sectionIndex=0,omittedSections=0;
        int added=0,removed=0,changed=0;
        for (Scalar scalar : scalars.values()) {
            if(fieldIndex++<scalarLimit)items.add(fieldJson(scalar.change(),scalar.oldReference(),scalar.newReference(),scalar.oldValue(),scalar.newValue()));
        }
        for (Map.Entry<String, Section> entry : sections.entrySet()) {
            Section section=entry.getValue();
            if(section.isEmpty())continue;
            int[] counts=section.counts.clone();
            List<Map<String,Object>> rows=new ArrayList<>();
            for(Row row:section.rows.values())if(row.action!=null){
                switch(row.action){case "INSERT" -> counts[0]++;case "DELETE" -> counts[1]++;case "UPDATE" -> counts[2]++;default -> { }}
                if(sectionIndex<sectionLimit && row.detailed&&storedRows<rowLimit){rows.add(row.json());storedRows++;}
            }
            int sectionRows=counts[0]+counts[1]+counts[2];totalRows+=sectionRows;
            added+=counts[0];removed+=counts[1];changed+=counts[2];
            if(sectionIndex++>=sectionLimit){omittedSections++;continue;}
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("field", entry.getKey());
            item.put("added", counts[0]);
            item.put("removed", counts[1]);
            item.put("changed", counts[2]);
            if(!rows.isEmpty())item.put("rows",rows);
            item.put("totalRows",sectionRows);item.put("storedRows",rows.size());item.put("omittedRows",sectionRows-rows.size());
            item.put("rowsTruncated",sectionRows>rows.size());
            items.add(item);
        }
        if(!items.isEmpty()){
            Map<String,Object> capture=new LinkedHashMap<>();
            capture.put("maxRows",MAX_DETAILED_ROWS);capture.put("maxPayloadBytes",MAX_PAYLOAD_BYTES);
            capture.put("totalRows",totalRows);capture.put("storedRows",storedRows);capture.put("omittedRows",totalRows-storedRows);
            capture.put("rowsTruncated",totalRows>storedRows);
            capture.put("omittedFields",scalars.size()-Math.min(scalarLimit,scalars.size()));capture.put("omittedSections",omittedSections);
            capture.put("added",added);capture.put("removed",removed);capture.put("changed",changed);
            capture.put("payloadTruncated",rowLimit<detailedRows||scalarLimit<scalars.size()||omittedSections>0);
            capture.put("recordCodeTruncated",recordCodeTruncated);capture.put("recordNameTruncated",recordNameTruncated);
            items.get(0).put("capture",capture);
        }
        return items;
    }

    private static void copySide(Map<String,Object> target,Map<String,Object> source,String side) {
        target.put(side,source.get(side));
        String reference=side+"Reference";
        if(source.containsKey(reference))target.put(reference,source.get(reference));else target.remove(reference);
        String value=side+"Value";
        if(source.containsKey(value))target.put(value,source.get(value));else target.remove(value);
    }

    static Map<String,Object> fieldJson(FieldChange change,FieldAuditLabels.Reference oldReference,FieldAuditLabels.Reference newReference) {
        return fieldJson(change,oldReference,newReference,null,null);
    }
    static Map<String,Object> fieldJson(FieldChange change,FieldAuditLabels.Reference oldReference,FieldAuditLabels.Reference newReference,
                                        Map<String,Object> oldValue,Map<String,Object> newValue) {
        Map<String,Object> item=new LinkedHashMap<>();
        item.put("field",change.field());item.put("old",change.oldValue());item.put("new",change.newValue());
        if(oldReference!=null)item.put("oldReference",oldReference.json());
        if(newReference!=null)item.put("newReference",newReference.json());
        if(oldValue!=null)item.put("oldValue",oldValue);if(newValue!=null)item.put("newValue",newValue);
        return item;
    }
    private static Map<String,Object> absent(){return Map.of("kind","ABSENT","truncated",false);}
    private static int bytes(List<Map<String,Object>> items){return toJson(items).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;}

    private static String toJson(List<Map<String, Object>> items) {
        try {
            return MAPPER.writeValueAsString(items);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize field audit snapshot",e);
        }
    }
}
