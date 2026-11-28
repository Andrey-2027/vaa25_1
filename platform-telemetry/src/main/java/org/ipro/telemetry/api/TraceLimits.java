package org.ipro.telemetry.api;

/** Per-operation limits; counters continue after detailed capture stops. */
public record TraceLimits(int sqlExecutions, int sqlTextLength, int payloadBytes) {
    public static final TraceLimits DEFAULT = new TraceLimits(2000, 4000, 1024 * 1024);
    public TraceLimits {
        if (sqlExecutions < 0 || sqlTextLength < 0 || payloadBytes < 4096)
            throw new IllegalArgumentException("Trace limits require nonnegative SQL limits and payloadBytes >= 4096");
    }
}
