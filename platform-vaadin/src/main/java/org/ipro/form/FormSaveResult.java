package org.ipro.form;

import org.ipro.identity.IdentifiableEntity;

import java.util.List;

/**
 * Результат сохранения формы (спецификация «Часть C.1»).
 *
 * <p>Единственный канал передачи исхода {@code save()}: успех несёт сохранённую
 * сущность, ошибка — человекочитаемые сообщения (валидация, исключения из use case)
 * и причину. После подтверждённого commit адаптер применяет UI через
 * {@code ItemForm.completeCommittedSave}: ошибка этого применения —
 * {@code CommittedUiFailure}, повторная запись запрещена до canonical recovery.
 * Исключения до подтверждения результата {@code ItemForm.save()} переводит в
 * {@code Failure}/{@code Conflict}.</p>
 *
 * <p>{@code Conflict} — отдельный исход, а не {@code Failure}: конфликт параллельного
 * сохранения ({@code @Version} в {@code BaseEntity}) означает, что данные формы
 * верны, но устарели. Host обязан оставить форму открытой и предложить перечитать,
 * а не показывать «ошибку сохранения».</p>
 *
 * <p>Владелец закрытия host-компонента (Dialog/Workspace) принимает решение по
 * {@link #success()}; use case/adapter форму не закрывают.</p>
 */
public sealed interface FormSaveResult<T extends IdentifiableEntity<Long>>
        permits FormSaveResult.Success, FormSaveResult.Failure, FormSaveResult.Conflict,
                FormSaveResult.CommittedUiFailure, FormSaveResult.Uncertain {

    boolean success();

    /** A confirmed write is independent of UI readiness. False does not prove rollback; check outcomeKnown(). */
    default boolean committed() { return this instanceof Success<?> || this instanceof CommittedUiFailure<?>; }

    /** False means the transaction outcome requires independent verification. */
    default boolean outcomeKnown() { return !(this instanceof Uncertain<?>); }

    /** No confirmation of commit or rollback. Retrying in the same opening is forbidden. */
    record Uncertain<T extends IdentifiableEntity<Long>>(Throwable cause) implements FormSaveResult<T> {
        public Uncertain { java.util.Objects.requireNonNull(cause); }
        public boolean success() { return false; }
    }

    enum Phase { APPLY, STATE_CALLBACK }

    /** The transaction completed; retrying the write is forbidden until canonical recovery. */
    record CommittedUiFailure<T extends IdentifiableEntity<Long>>(T saved, Phase phase, Throwable cause)
            implements FormSaveResult<T> {
        public CommittedUiFailure {
            java.util.Objects.requireNonNull(saved);
            java.util.Objects.requireNonNull(saved.getId(), "Committed entity requires an id");
            java.util.Objects.requireNonNull(phase);
            java.util.Objects.requireNonNull(cause);
        }
        public boolean success() { return false; }
    }

    /** Успешное сохранение; {@code saved} — персистентная сущность. */
    record Success<T extends IdentifiableEntity<Long>>(T saved) implements FormSaveResult<T> {
        public boolean success() {
            return true;
        }
    }

    /** Ошибка сохранения; {@code messages} — сообщения для показа пользователю. */
    record Failure<T extends IdentifiableEntity<Long>>(List<String> messages, Throwable cause)
            implements FormSaveResult<T> {
        public boolean success() {
            return false;
        }
    }

    /**
     * Конфликт оптимистичной блокировки: запись изменена другим пользователем/сеансом
     * после загрузки в форму (несовпадение {@code @Version}).
     *
     * <p>{@code messages} — текст для показа (форма остается открытой, данные не потеряны);
     * {@code cause} — исходное {@code ObjectOptimisticLockingFailureException} /
     * {@code OptimisticLockException}. Перевод выполняется в единственной точке —
     * {@code ItemForm.save()} (граница {@link FormSaveHandler}); host читает
     * {@code Conflict} явно, чтобы предложить пользователю перечитать данные.</p>
     */
    record Conflict<T extends IdentifiableEntity<Long>>(List<String> messages, Throwable cause)
            implements FormSaveResult<T> {
        public boolean success() {
            return false;
        }
    }
}
