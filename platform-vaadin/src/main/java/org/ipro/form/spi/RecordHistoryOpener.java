package org.ipro.form.spi;

/** Application extension for opening the shared saved-history lane above an item card.
 * Implementations must recheck administrative access before reading or showing history.
 * Neither method may save, flush or apply bindings of the originating card.
 */
public interface RecordHistoryOpener {
    /** Type/configuration capability only; no JDBC and no claim that events exist. */
    boolean supports(Class<?> historyEntityType);

    /** Open for a mapped root type and positive persisted ID; reject unauthorized callers. */
    void open(Class<?> historyEntityType, Long historyEntityId);
}
