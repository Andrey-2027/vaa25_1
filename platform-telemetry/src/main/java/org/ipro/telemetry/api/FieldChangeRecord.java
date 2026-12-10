package org.ipro.telemetry.api;

import java.time.Instant;

/**
 * Запись изменения полей сущности (field-level audit): одна строка на факт
 * изменения записи (а не на изменённое поле). Список изменений — JSON-массив
 * в {@code payload}: {@code [{"field":"price","old":"100","new":"150"}, ...]};
 * для табличных частей — сводки {@code {"field":"<Row>","added":N,"removed":N,"changed":N}}.
 * Новые сводки содержат rows с историческими id/номером/подписью строки, действием и changes;
 * прежние счётчики и число элементов верхнего массива сохраняют смысл.
 * Доступные исторические сведения о ссылках — дополнительные oldReference/newReference.
 * Код/имя родителя хранятся отдельно и не увеличивают fieldCount.
 */
public record FieldChangeRecord(
        Instant changedAt,
        String changeType,   // INSERT | UPDATE | DELETE
        String entity,
        String entityId,
        String userId,
        String traceId,
        int fieldCount,
        String payload,
        String recordCode,
        String recordName,
        Integer payloadVersion,
        String operationId,
        String instanceId,
        String runId) {
    /** Version of the additive array format with typed values, row folding and capture limits. */
    public static final int CURRENT_PAYLOAD_VERSION = 2;

    /** Existing producers have no confirmed operation identity. */
    public FieldChangeRecord(Instant changedAt,String changeType,String entity,String entityId,
                             String userId,String traceId,int fieldCount,String payload,
                             String recordCode,String recordName,Integer payloadVersion) {
        this(changedAt,changeType,entity,entityId,userId,traceId,fieldCount,payload,recordCode,recordName,payloadVersion,null,null,null);
    }

    /** Unversioned producers retain their original contract; labels do not imply a format version. */
    public FieldChangeRecord(Instant changedAt, String changeType, String entity, String entityId,
                             String userId, String traceId, int fieldCount, String payload,
                             String recordCode,String recordName) {
        this(changedAt,changeType,entity,entityId,userId,traceId,fieldCount,payload,recordCode,recordName,null);
    }
    /** Existing producers keep writing records without a historical label. */
    public FieldChangeRecord(Instant changedAt, String changeType, String entity, String entityId,
                             String userId, String traceId, int fieldCount, String payload) {
        this(changedAt, changeType, entity, entityId, userId, traceId, fieldCount, payload, null, null, null);
    }
}
