package org.ipro.telemetry.core;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.event.spi.PostInsertEvent;
import org.hibernate.event.spi.PostInsertEventListener;
import org.hibernate.event.spi.PreDeleteEvent;
import org.hibernate.event.spi.PreDeleteEventListener;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.hibernate.event.spi.PreUpdateEvent;
import org.hibernate.event.spi.PreUpdateEventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Field-level аудит (этап 10): захват изменений сущностей на событиях
 * Hibernate flush'а. Регистрируется Hibernate'ом (Integrator, без Spring),
 * конфигурация и контекст — через {@link FieldAuditBridge} и
 * {@link SqlTimingBridge}.
 * <p>
 * Скалярные поля: {@code oldState[]/state[]} из события по индексам
 * {@code persister.getPropertyNames()} — Hibernate уже вычислил изменения
 * (dirty checking), ничего грузить из БД не нужно.
 * <p>
 * Строки табличных частей (@TableSectionMetadata) диффятся теми же событиями
 * на row-сущности и агрегируются в сводку родителя (added/removed/changed) —
 * единая модель для обеих схем (PrdSpec @OneToMany и ReceivingDocument
 * с отдельными сущностями строк). В rows сохраняются снимки строк на момент события;
 * повторные события одной строки сворачиваются накопителем по её ID.
 * <p>
 * INSERT фиксируется на PostInsertEvent, а не PreInsert: при identity-колонках
 * (bigserial, как в этой БД) id в PreInsertEvent ещё null, а журнал обязан
 * иметь entity_id в каждой строке.
 * <p>
 * При активной транзакции изменения передаются её издателю уже во время flush.
 * После commit публикуются захваченные снимки; rollback отбрасывает их.
 * Без транзакции сохраняется накопитель операции либо непосредственная публикация.
 */
public final class FieldAuditListener
        implements PostInsertEventListener, PreInsertEventListener,
        PreUpdateEventListener, PreDeleteEventListener {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.field-audit");

    /** Имя аннотации табличных частей — по имени, без зависимости от домена (паттерн EntitySnapshot). */
    private static final String TABLE_SECTION_METADATA =
            "org.ipro.metadata.annotation.TableSectionMetadata";
    private static final int MAX_VALUE_CHARS = 200;

    @Override
    public boolean onPreInsert(PreInsertEvent event) {
        // INSERT фиксируется на PostInsertEvent: identity-генерация даёт null id
        // в PreInsertEvent, а строка журнала обязана иметь entity_id.
        return false;
    }

    @Override
    public void onPostInsert(PostInsertEvent event) {
        handle(event, "INSERT", null, event.getState(),
                event.getPersister().getPropertyNames());
    }

    @Override
    public boolean onPreUpdate(PreUpdateEvent event) {
        handle(event, "UPDATE", event.getOldState(), event.getState(),
                event.getPersister().getPropertyNames());
        return false;
    }

    @Override
    public boolean onPreDelete(PreDeleteEvent event) {
        handle(event, "DELETE", event.getDeletedState(), null,
                event.getPersister().getPropertyNames());
        return false;
    }

    private void handle(org.hibernate.event.spi.AbstractDatabaseOperationEvent event,
                        String type, Object[] oldState, Object[] state, String[] propertyNames) {
        if (!TelemetryGuard.isEnabled() || TelemetryGuard.isInsideLogging()) {
            return;
        }
        Object entity = event.getEntity();
        if (entity == null) {
            return;
        }
        Class<?> entityClass = FieldAuditLabels.type(entity);
        String entityName = entityClass.getSimpleName();
        try {
            // Hibernate's mapping also identifies a null collection on INSERT/DELETE.
            var propertyTypes=event.getPersister().getPropertyTypes();
            if(propertyTypes!=null) {
                if(oldState!=null)oldState=oldState.clone();if(state!=null)state=state.clone();
                for(int i=0;i<propertyTypes.length;i++)if(propertyTypes[i].isCollectionType()){
                    if(oldState!=null)oldState[i]=List.of();if(state!=null)state[i]=List.of();
                }
            }
            Map<String,Object> capturedState=FieldAuditLabels.state(propertyNames,state==null?oldState:state);
            Annotation section = annotationByClassName(entityClass, TABLE_SECTION_METADATA);
            if (section != null) {
                // A section row has no independent audit policy, even if explicitly whitelisted.
                ParentRef parent = parentRef(section,capturedState,event.getSession());
                if("UPDATE".equals(type) && oldState!=null) {
                    var previousState=FieldAuditLabels.state(propertyNames,oldState);
                    ParentRef previous=parentRef(section,previousState,event.getSession());
                    if(!sameParent(previous,parent)) {
                        if(previous!=null && FieldAuditBridge.isAudited(previous.entityClass,previous.entityName))
                            recordSection(previous,entityClass,event.getId(),section,"DELETE",oldState,null,
                                    propertyNames,previousState,event.getSession());
                        if(parent!=null && FieldAuditBridge.isAudited(parent.entityClass,parent.entityName))
                            recordSection(parent,entityClass,event.getId(),section,"INSERT",null,state,
                                    propertyNames,capturedState,event.getSession());
                        return;
                    }
                }
                if (parent != null && FieldAuditBridge.isAudited(parent.entityClass, parent.entityName)) {
                    recordSection(parent, entityClass, event.getId(), section, type, oldState, state,
                            propertyNames, capturedState, event.getSession());
                }
                return;
            }
            if (!FieldAuditBridge.isAudited(entityClass, entityName)) {
                return;
            }
            Object id = event.getId();
            if (id == null) {
                return;
            }
            recordScalars(entityName, String.valueOf(id), type, oldState, state, propertyNames, event.getSession(),
                    FieldAuditLabels.label(entityClass,capturedState));
        } catch (RuntimeException e) {
            // аудит не должен ронять бизнес-flush
            log.warn("field audit capture failed for {}: {}", entityName, e.toString());
        }
    }

    // ---------------------------------------------------------- скалярные поля

    private void recordScalars(String entityName, String entityId, String type,
                               Object[] oldState, Object[] state, String[] propertyNames,
                               SharedSessionContractImplementor session,FieldAuditLabels.Label label) {
        List<CapturedChange> changes = diffFields(type, oldState, state, propertyNames,session);
        if (changes.isEmpty()) {
            return;
        }
        Operation operation = SqlTimingBridge.currentOperation();
        FieldAuditPublisher.capture(entityName, entityId, operation, session, acc -> {
            acc.setType(type);
            acc.label(label,true);
            for (CapturedChange change : changes) {
                acc.addScalar(change.scalar(),change.oldReference(),change.newReference(),change.oldValue(),change.newValue());
            }
        });
    }

    /** Отличия oldState/state по именам свойств (redaction применяется сразу). */
    private record CapturedChange(FieldChange scalar,FieldAuditLabels.Reference oldReference,FieldAuditLabels.Reference newReference,
                                  Map<String,Object> oldValue,Map<String,Object> newValue) { }

    private List<CapturedChange> diffFields(String type, Object[] oldState, Object[] state,
                                         String[] propertyNames,SharedSessionContractImplementor session) {
        return diffFields(type,oldState,state,propertyNames,session,false,null);
    }

    private List<CapturedChange> diffFields(String type, Object[] oldState, Object[] state,
                                         String[] propertyNames,SharedSessionContractImplementor session,
                                         boolean snapshot,String excludedField) {
        List<CapturedChange> changes = new ArrayList<>();
        for (int i = 0; i < propertyNames.length; i++) {
            String field = propertyNames[i];
            if(field.equals(excludedField))continue;
            Object oldValue = oldState == null ? null : oldState[i];
            Object newValue = state == null ? null : state[i];
            if(oldState==null&&"UPDATE".equals(type))oldValue=org.hibernate.bytecode.enhance.spi.LazyPropertyInitializer.UNFETCHED_PROPERTY;
            if(oldValue instanceof Collection<?> || newValue instanceof Collection<?>
                    || oldValue instanceof Map<?,?> || newValue instanceof Map<?,?>)continue;
            if(oldValue==newValue && !snapshot)continue;
            if (FieldAuditBridge.isRedacted(field)) {
                if((oldValue==null||FieldAuditLabels.scalar(oldValue,MAX_VALUE_CHARS)!=null)
                        &&(newValue==null||FieldAuditLabels.scalar(newValue,MAX_VALUE_CHARS)!=null)&&Objects.equals(oldValue,newValue)&&!snapshot)continue;
                changes.add(captured(field,oldValue,newValue,oldState!=null||"UPDATE".equals(type),state!=null,null,null,true));
                continue;
            }
            var oldReference=FieldAuditLabels.reference(oldValue,session);
            var newReference=FieldAuditLabels.reference(newValue,session);
            if (oldReference!=null && newReference!=null && Objects.equals(oldReference.type(),newReference.type())
                    && Objects.equals(oldReference.id(),newReference.id()))continue;
            if(!snapshot && oldReference==null&&newReference==null
                    && (oldValue==null||FieldAuditLabels.scalar(oldValue,MAX_VALUE_CHARS)!=null)
                    && (newValue==null||FieldAuditLabels.scalar(newValue,MAX_VALUE_CHARS)!=null) && Objects.equals(oldValue,newValue)) {
                continue;
            }
            changes.add(captured(field,oldValue,newValue,oldState!=null||"UPDATE".equals(type),state!=null,oldReference,newReference,false));
        }
        return changes;
    }

    private static CapturedChange captured(String field,Object old,Object next,boolean oldPresent,boolean newPresent,
                                          FieldAuditLabels.Reference oldReference,FieldAuditLabels.Reference newReference,boolean masked) {
        var before=FieldAuditLabels.value(old,oldReference,oldPresent,masked,MAX_VALUE_CHARS);
        var after=FieldAuditLabels.value(next,newReference,newPresent,masked,MAX_VALUE_CHARS);
        return new CapturedChange(new FieldChange(field,before.text(),after.text()),oldReference,newReference,before.metadata(),after.metadata());
    }

    // --------------------------------------------------- табличные части (строки)

    private void recordSection(ParentRef parent, Class<?> rowClass, Object rowId, Annotation section, String type,
                               Object[] oldState,Object[] state,String[] propertyNames,Map<String,Object> capturedState,
                               SharedSessionContractImplementor session) {
        if(rowId==null)return;
        String parentField=annotationString(section,"parentField");
        boolean snapshot=!"UPDATE".equals(type);
        var changes=diffFields(type,oldState,state,propertyNames,session,snapshot,parentField);
        var label=FieldAuditLabels.label(rowClass,capturedState);
        String numberField=annotationString(section,"lineNumberField");
        Object number=numberField==null?null:capturedState.get(numberField);
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("id",FieldAuditLabels.scalar(rowId,100));
        row.put("lineNumber",FieldAuditBridge.isRedacted(numberField)?null:FieldAuditLabels.scalar(number,MAX_VALUE_CHARS));
        row.put("code",label.code());row.put("name",label.name());row.put("action",type);
        row.put("codeTruncated",label.codeTruncated());row.put("nameTruncated",label.nameTruncated());
        row.put("changes",changes.stream().map(change->FieldAuditAccumulator.fieldJson(
                change.scalar(),change.oldReference(),change.newReference(),change.oldValue(),change.newValue())).toList());
        Map<String,Object> oldHeader=new LinkedHashMap<>(row);
        if("UPDATE".equals(type) && oldState!=null) {
            var beforeState=FieldAuditLabels.state(propertyNames,oldState);
            var beforeLabel=FieldAuditLabels.label(rowClass,beforeState);
            oldHeader.put("code",beforeLabel.code());oldHeader.put("name",beforeLabel.name());
            oldHeader.put("codeTruncated",beforeLabel.codeTruncated());oldHeader.put("nameTruncated",beforeLabel.nameTruncated());
            oldHeader.put("lineNumber",FieldAuditBridge.isRedacted(numberField)?null:
                    FieldAuditLabels.scalar(beforeState.get(numberField),MAX_VALUE_CHARS));
        }
        Operation operation = SqlTimingBridge.currentOperation();
        FieldAuditPublisher.capture(parent.entityName, parent.entityId, operation, session, acc -> {
            acc.setType("UPDATE");
            acc.label(parent.label(),false);
            acc.addSection(rowClass.getSimpleName(), type, row,oldHeader);
        });
    }

    // ---------------------------------------------------------------- утилиты

    private static boolean sameParent(ParentRef before,ParentRef after) {
        return before==null ? after==null : after!=null
                && before.entityClass.equals(after.entityClass) && before.entityId.equals(after.entityId);
    }

    /** Родитель строки табличной части (по @TableSectionMetadata.parentField) или null. */
    private static ParentRef parentRef(Annotation annotation,Map<String,Object> state,SharedSessionContractImplementor session) {
        String parentField = annotationString(annotation, "parentField");
        if (parentField == null || parentField.isBlank()) {
            return null;
        }
        Object parent = state.get(parentField);
        if (parent == null) {
            return null;
        }
        Object parentId = FieldAuditLabels.id(parent,session);
        if (parentId == null) {
            return null;
        }
        return new ParentRef(FieldAuditLabels.type(parent).getSimpleName(),
                String.valueOf(parentId),FieldAuditLabels.type(parent),
                FieldAuditLabels.label(FieldAuditLabels.type(parent),FieldAuditLabels.loadedState(parent)));
    }

    private static Annotation annotationByClassName(Class<?> type, String annotationClassName) {
        try {
            @SuppressWarnings("unchecked")
            Class<? extends Annotation> annotationClass =
                    (Class<? extends Annotation>) Class.forName(annotationClassName);
            return type.getAnnotation(annotationClass);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static String annotationString(Annotation annotation, String methodName) {
        try {
            Method method = annotation.getClass().getMethod(methodName);
            return String.valueOf(method.invoke(annotation));
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            return null;
        }
    }

    /** Ссылка на родителя строки табличной части. */
    record ParentRef(String entityName, String entityId, Class<?> entityClass,FieldAuditLabels.Label label) {
    }
}
