package org.ipro.telemetry.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;

/** Collects duration and outcome counters per scope, operation and threshold. */
public final class PerfCounterStore {

    enum Scope {
        ACTION("action"), LIST_PAGE("listPage"), SERVICE("service"), SQL("sql");

        final String id;

        Scope(String id) {
            this.id = id;
        }
    }

    private final long windowNanos;
    private final long methodThresholdMs;
    private final long actionThresholdMs;
    private final long sqlThresholdMs;
    private final Clock clock;
    private final LongSupplier ticker;
    private final ReentrantReadWriteLock windowLock = new ReentrantReadWriteLock();
    private Window current;

    public PerfCounterStore(long windowSeconds) {
        this(windowSeconds, 200, 500, 100);
    }

    public PerfCounterStore(long windowSeconds, long methodThresholdMs, long actionThresholdMs, long sqlThresholdMs) {
        this(windowSeconds, methodThresholdMs, actionThresholdMs, sqlThresholdMs, Clock.systemUTC(), System::nanoTime);
    }

    PerfCounterStore(long windowSeconds, long methodThresholdMs, long actionThresholdMs, long sqlThresholdMs,
                     Clock clock, LongSupplier ticker) {
        this.windowNanos = TimeUnit.SECONDS.toNanos(windowSeconds);
        this.methodThresholdMs = methodThresholdMs;
        this.actionThresholdMs = actionThresholdMs;
        this.sqlThresholdMs = sqlThresholdMs;
        this.clock = clock;
        this.ticker = ticker;
        this.current = new Window(clock.instant(), ticker.getAsLong());
    }

    /** Retains the legacy recording path without assigning its rows a metric version. */
    public void record(String key, long durationNanos) {
        record(new MetricKey(key, null, null), durationNanos, null, null);
    }

    void record(Scope scope, String name, long durationNanos, Long ownNanos, Boolean failed) {
        String key = scope == Scope.LIST_PAGE ? name : scope.id + ":" + name;
        record(new MetricKey(key, scope, thresholdMs(scope)), durationNanos, ownNanos, failed);
    }

    boolean isSlow(Scope scope, long durationNanos) {
        return meetsThreshold(durationNanos, thresholdMs(scope));
    }

    private long thresholdMs(Scope scope) {
        return switch (scope) {
            case ACTION, LIST_PAGE -> actionThresholdMs;
            case SERVICE -> methodThresholdMs;
            case SQL -> sqlThresholdMs;
        };
    }

    private static boolean meetsThreshold(long durationNanos, long thresholdMs) {
        return TimeUnit.NANOSECONDS.toMillis(durationNanos) >= thresholdMs;
    }

    private void record(MetricKey key, long durationNanos, Long ownNanos, Boolean failed) {
        var lock = windowLock.readLock();
        lock.lock();
        try {
            var counter = current.counters.computeIfAbsent(key, ignored -> new Counter());
            boolean slow = key.thresholdMs() != null && meetsThreshold(durationNanos, key.thresholdMs());
            counter.record(durationNanos, ownNanos, failed, slow);
        } finally {
            lock.unlock();
        }
    }

    public WindowSnapshot rollWindow() {
        return rotate(false);
    }

    /** Detaches the active window even if the configured interval has not elapsed. */
    WindowSnapshot flushWindow() {
        return rotate(true);
    }

    private WindowSnapshot rotate(boolean force) {
        Window finished;
        Instant end;
        boolean partial;
        var lock = windowLock.writeLock();
        lock.lock();
        try {
            long now = ticker.getAsLong();
            partial = now - current.startNanos < windowNanos;
            if (partial && !force) {
                return null;
            }
            finished = current;
            Instant wallTime = clock.instant();
            end = wallTime.isBefore(finished.start) ? finished.start : wallTime;
            current = new Window(end, now);
        } finally {
            lock.unlock();
        }
        // All writers to the previous map finished before the swap.
        List<CounterSnapshot> snapshots = new ArrayList<>(finished.counters.size());
        finished.counters.forEach((key, counter) -> snapshots.add(counter.snapshot(key)));
        return new WindowSnapshot(finished.start, List.copyOf(snapshots), end, partial);
    }

    public Map<String, Counter> counters() {
        var lock = windowLock.readLock();
        lock.lock();
        try {
            Map<String, Counter> result = new java.util.HashMap<>();
            current.counters.forEach((key, counter) -> result.put(key.key(), counter));
            return Map.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    public record WindowSnapshot(Instant windowStart, List<CounterSnapshot> snapshots, Instant windowEnd,
                                 boolean partial) {
        public WindowSnapshot(Instant windowStart, List<CounterSnapshot> snapshots) {
            this(windowStart, snapshots, null, false);
        }
    }

    public record CounterSnapshot(String key, long count, double totalMs, double avgMs,
                                  double minMs, double maxMs, double p95Ms, String scope,
                                  Long thresholdMs, Long slowCount, Long errorCount, Double ownTotalMs) {
        public CounterSnapshot(String key, long count, double totalMs, double avgMs, double minMs,
                               double maxMs, double p95Ms) {
            this(key, count, totalMs, avgMs, minMs, maxMs, p95Ms, null, null, null, null, null);
        }
    }

    private record MetricKey(String key, Scope scope, Long thresholdMs) { }

    private static final class Window {
        private final Instant start;
        private final long startNanos;
        private final ConcurrentHashMap<MetricKey, Counter> counters = new ConcurrentHashMap<>();

        private Window(Instant start, long startNanos) {
            this.start = start;
            this.startNanos = startNanos;
        }
    }

    private static final class Counter {
        private static final int RING_SIZE = 100;

        private long count;
        private long totalNanos;
        private long minNanos = Long.MAX_VALUE;
        private long maxNanos = Long.MIN_VALUE;
        private long slowCount;
        private long errorCount;
        private long knownOutcomes;
        private long ownTotalNanos;
        private long knownOwnTimes;
        private final long[] ring = new long[RING_SIZE];

        synchronized void record(long durationNanos, Long ownNanos, Boolean failed, boolean slow) {
            ring[(int) (count % RING_SIZE)] = durationNanos;
            count++;
            totalNanos += durationNanos;
            minNanos = Math.min(minNanos, durationNanos);
            maxNanos = Math.max(maxNanos, durationNanos);
            if (slow) {
                slowCount++;
            }
            if (failed != null) {
                knownOutcomes++;
                if (failed) {
                    errorCount++;
                }
            }
            if (ownNanos != null) {
                knownOwnTimes++;
                ownTotalNanos += ownNanos;
            }
        }

        CounterSnapshot snapshot(MetricKey key) {
            long[] values = Arrays.copyOf(ring, (int) Math.min(count, RING_SIZE));
            Arrays.sort(values);
            long p95Nanos = values[(int) (values.length * 0.95)];
            return new CounterSnapshot(key.key(), count, ms(totalNanos), ms((double) totalNanos / count),
                    ms(minNanos), ms(maxNanos), ms(p95Nanos), key.scope() == null ? null : key.scope().id,
                    key.thresholdMs(), key.scope() == null ? null : slowCount, knownOutcomes == count ? errorCount : null,
                    knownOwnTimes == count ? ms(ownTotalNanos) : null);
        }
    }

    private static double ms(double nanos) {
        return nanos / 1_000_000.0;
    }
}
