package org.ipro.form;

import org.ipro.form.builtin.ItemForm;
import org.ipro.identity.IdentifiableEntity;

/**
 * Обработчик сохранения формы (спецификация «Часть C.1»).
 *
 * <p>Инкапсулирует сценарий сохранения (use case, адаптер агрегата или generic
 * сервис). Устанавливается на форму через {@code ItemForm.setSaveHandler(...)};
 * точка входа — {@code ItemForm.save()}, который сначала валидирует форму,
 * затем делегирует сюда.</p>
 *
 * <p>Реализация не должна закрывать форму/диалог — закрытием владеет host
 * (Dialog/Workspace), читающий {@link FormSaveResult}.</p>
 */
public interface FormSaveHandler<T extends IdentifiableEntity<Long>> {

    /**
     * UI save must own its outer transaction boundary. A REQUIRED return inside
     * an ambient transaction does not confirm commit. Call before harvesting/writing,
     * including in custom handlers invoked directly rather than through ItemForm.
     */
    static void requireCommitBoundary() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Сохранение карточки внутри внешней транзакции запрещено");
        }
    }

    FormSaveResult<T> save(ItemForm<T> form);
}
