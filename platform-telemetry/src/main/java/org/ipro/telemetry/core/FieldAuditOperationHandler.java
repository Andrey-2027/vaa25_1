package org.ipro.telemetry.core;

import java.util.Map;

import org.ipro.telemetry.api.EventSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Персист field-level аудита при завершении операции (корневого фрейма).
 * <p>
 * Транзакционные изменения listener передаёт издателю при захвате, независимо
 * от срока жизни операции. Оставшиеся накопители передаются тому же издателю:
 * активная Spring-транзакция публикует их после commit, без транзакции — сразу.
 * <p>
 * При неудачной операции (isFailed) оставшиеся накопители операции отбрасываются.
 * Снимки, захваченные listener в транзакции, определяются её фактическим исходом.
 */
public final class FieldAuditOperationHandler implements OperationCompletionHandler {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.field-audit");

    private final EventSink sink;

    public FieldAuditOperationHandler(EventSink sink) {
        this.sink = sink;
    }

    @Override
    public void onOperationComplete(Operation operation) {
        if (operation == null || operation.isFailed()) {
            return;
        }
        Map<String, FieldAuditAccumulator> changes = operation.takeFieldAudit();
        if (changes.isEmpty()) {
            return;
        }
        for (FieldAuditAccumulator acc : changes.values()) {
            if (acc.isEmpty()) {
                continue;
            }
            try {
                FieldAuditPublisher.publish(acc.toRecord(), sink);
            } catch (RuntimeException e) {
                // падение записи аудита не роняет бизнес-операцию
                log.warn("field audit write failed: {}", e.toString());
            }
        }
    }
}
