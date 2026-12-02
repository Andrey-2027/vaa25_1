package org.ipro.telemetry.core;

import java.util.function.Supplier;

/**
 * Статический выключатель перехвата и guard от рекурсии.
 * <p>
 * {@link #isInsideLogging()} поднимается на время записи собственных
 * событий телеметрии — чтобы журнал не логировал сам себя.
 * {@link #isEnabled()} отражает общий включатель подсистемы.
 */
public final class TelemetryGuard {

    private static volatile boolean enabled = true;
    private static final ThreadLocal<Boolean> INSIDE_LOGGING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private TelemetryGuard() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isInsideLogging() {
        return INSIDE_LOGGING.get();
    }

    public static void insideLogging(Runnable action) {
        insideLogging(() -> {
            action.run();
            return null;
        });
    }

    static <T> T insideLogging(Supplier<T> action) {
        INSIDE_LOGGING.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            INSIDE_LOGGING.remove();
        }
    }
}
