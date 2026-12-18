package org.ipro.telemetry.api;

/**
 * Единственная точка записи событий телеметрии.
 * <p>
 * {@link #accept} — асинхронный путь (fire-and-forget) для перф-событий:
 * потеря при переполнении очереди допустима и фиксируется счётчиком.
 * <p>
 * {@link #acceptDurable} — надёжный путь для SECURITY-событий:
 * запись выполняется синхронно; исторический void-контракт отражает сбои в health.
 * Для подтверждения вызывающему использовать {@link #acceptDurableConfirmed}.
 */
public interface EventSink {

    void accept(TelemetryEvent event);

    void acceptDurable(TelemetryEvent event);

    /** True only after a committed synchronous write. Unknown/custom sinks fail closed. */
    default boolean acceptDurableConfirmed(TelemetryEvent event) { return false; }

    /** Stage one SECURITY event in the caller's current writable transaction on the same
     * datasource. True confirms insertion only; the caller must commit before reporting success.
     * Never starts/commits a transaction or obtains a second connection. Errors must roll back
     * the caller's change. Unsupported/custom sinks return false by default. */
    default boolean acceptSecurityInCurrentTransaction(TelemetryEvent event) { return false; }

    /** Персист L0-агрегата окна в perf_stats (некритичный путь, fire-and-forget). */
    void acceptStats(AggregateStats stats);

    /**
     * Запись field-level аудита (entity_change_log). По умолчанию — no-op:
     * реализует AsyncEventSink. Асинхронный путь (fire-and-forget).
     */
    default void acceptFieldChange(FieldChangeRecord change) {
    }

    /**
     * Синхронная запись снимка аудита отдельной транзакцией. Для бизнес-транзакции
     * вызывается издателем истории после успешного commit. Атомарность аудита
     * с бизнес-изменением не гарантируется; сбой записи отражается в health sink.
     */
    default void acceptFieldChangeDurable(FieldChangeRecord change) {
    }

    void flush();

    /** true — sink-заглушка (БД-журнал выключен); события не пишутся никуда. */
    default boolean isNoop() {
        return false;
    }
}
