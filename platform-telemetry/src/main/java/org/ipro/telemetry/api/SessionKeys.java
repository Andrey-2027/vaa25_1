package org.ipro.telemetry.api;

import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** Диагностический ключ интерактивного входа в атрибутах серверного сеанса. */
public final class SessionKeys {

    private static final String ATTRIBUTE = "org.ipro.telemetry.sessionKey";
    private static final ThreadLocal<UUID> CURRENT = new ThreadLocal<>();

    private SessionKeys() {
    }

    /** Вызывается при успешном интерактивном входе, после фиксации нового сеанса безопасности. */
    public static void startInteractiveLogin(BiConsumer<String, Object> sessionAttributeWriter) {
        sessionAttributeWriter.accept(ATTRIBUTE, UUID.randomUUID());
    }

    /** Возвращает ключ или null, если в этом сеансе ещё нет диагностического ключа. */
    public static UUID read(Function<String, Object> sessionAttributeReader) {
        Object value = sessionAttributeReader.apply(ATTRIBUTE);
        return value instanceof UUID key ? key : null;
    }

    /** Ключ, подтверждённый границей запроса или явно перенесённый в фоновую задачу. */
    public static UUID current() {
        return CURRENT.get();
    }

    /** Привязка к текущему потоку. Закрытие восстанавливает внешнюю привязку. */
    public static Scope bind(UUID key) {
        UUID previous = CURRENT.get();
        setCurrent(key);
        return () -> setCurrent(previous);
    }

    private static void setCurrent(UUID key) {
        if (key == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(key);
        }
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
