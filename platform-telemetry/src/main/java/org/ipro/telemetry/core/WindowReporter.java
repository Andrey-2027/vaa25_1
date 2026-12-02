package org.ipro.telemetry.core;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Периодически (раз в окно L0) снимает агрегаты из PerfCounterStore,
 * логирует сводку по суммарному времени и персистит агрегаты в perf_stats
 * через {@link EventSink}.
 */
public final class WindowReporter implements Runnable, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger("ipro.telemetry.stats");
    private static final int METRICS_VERSION = 1;

    private final PerfCounterStore store;
    private final long windowSeconds;
    private final EventSink sink;
    private final Supplier<Origin> origin;
    private final Duration shutdownTimeout;
    private final CountDownLatch stopRequested = new CountDownLatch(1);
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final AtomicBoolean closing = new AtomicBoolean();

    public WindowReporter(PerfCounterStore store, long windowSeconds, EventSink sink) {
        this(store, windowSeconds, sink, Operation.defaultOrigin());
    }

    public WindowReporter(PerfCounterStore store, long windowSeconds, EventSink sink, Origin origin) {
        this(store, windowSeconds, sink, origin, AsyncEventSink.DEFAULT_DRAIN_TIMEOUT);
    }

    public WindowReporter(PerfCounterStore store, long windowSeconds, EventSink sink, Origin origin,
                          Duration shutdownTimeout) {
        this(() -> origin, store, windowSeconds, sink, shutdownTimeout);
    }

    public WindowReporter(OperationContext context, PerfCounterStore store, long windowSeconds, EventSink sink,
                          Duration shutdownTimeout) {
        this(context::origin, store, windowSeconds, sink, shutdownTimeout);
    }

    private WindowReporter(Supplier<Origin> origin, PerfCounterStore store, long windowSeconds, EventSink sink,
                           Duration shutdownTimeout) {
        if (shutdownTimeout.isNegative()) {
            throw new IllegalArgumentException("Shutdown timeout must be non-negative");
        }
        this.store = store;
        this.windowSeconds = Math.max(5, windowSeconds);
        this.sink = sink;
        this.origin = origin;
        this.shutdownTimeout = shutdownTimeout;
        Thread reporter = new Thread(this, "telemetry-window-reporter");
        reporter.setDaemon(true);
        reporter.start();
    }

    @Override
    public void run() {
        try {
            while (!stopRequested.await(windowSeconds, TimeUnit.SECONDS)) {
                try {
                    publish(store.rollWindow());
                } catch (RuntimeException e) {
                    log.warn("failed to publish telemetry window", e);
                }
            }
            try {
                publish(store.flushWindow());
            } finally {
                if (sink != null && !(sink instanceof AsyncEventSink)) {
                    sink.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Final telemetry window publication interrupted");
        } catch (RuntimeException e) {
            log.warn("Failed to publish or flush the final telemetry window", e);
        } finally {
            stopped.countDown();
        }
    }

    private void publish(PerfCounterStore.WindowSnapshot window) {
        if (window == null || window.snapshots().isEmpty()) {
            return;
        }
        report(window.snapshots());
        if (sink == null || sink.isNoop()) {
            return;
        }
        Origin windowOrigin = origin.get();
        List<AggregateStats> rows = window.snapshots().stream().map(s -> new AggregateStats(
                s.key(), s.count(), s.totalMs(), s.avgMs(), s.minMs(), s.maxMs(), s.p95Ms(), window.windowStart(),
                s.scope() == null ? null : METRICS_VERSION, s.scope(), s.thresholdMs(), s.slowCount(), s.errorCount(),
                s.ownTotalMs(), window.windowEnd(), window.partial(),
                windowOrigin.instanceId(), windowOrigin.runId(), windowOrigin.build()
        )).toList();
        if (sink instanceof AsyncEventSink async) {
            async.writeStatsWindow(rows);
        } else {
            rows.forEach(sink::acceptStats);
        }
    }

    private void report(List<PerfCounterStore.CounterSnapshot> snapshots) {
        List<PerfCounterStore.CounterSnapshot> top = snapshots.stream()
                .sorted(Comparator.comparingDouble(PerfCounterStore.CounterSnapshot::totalMs).reversed())
                .limit(15)
                .toList();
        StringBuilder sb = new StringBuilder("L0 window aggregate (calls, avg ms, max ms, p95 ms):\n");
        for (PerfCounterStore.CounterSnapshot s : top) {
            sb.append(String.format("  %-60s %6d %9.2f %9.2f %9.2f%n",
                    s.key(), s.count(), s.avgMs(), s.maxMs(), s.p95Ms()));
        }
        log.info(sb.toString());
    }

    @Override
    public void close() {
        stop(false);
    }

    /** Spring destruction callback. The reporter and JDBC sink share a single wait budget. */
    public void shutdown() {
        stop(true);
    }

    private void stop(boolean closeSink) {
        if (!closing.compareAndSet(false, true) && !closeSink) {
            return;
        }
        long deadline = System.nanoTime() + shutdownTimeout.toNanos();
        stopRequested.countDown();
        try {
            if (!stopped.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                log.warn("Final telemetry window could not be confirmed within {}", shutdownTimeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Wait for the final telemetry window was interrupted");
        } finally {
            if (sink instanceof AsyncEventSink async) {
                if (closeSink) {
                    async.shutdownBefore(deadline);
                } else {
                    async.flushBefore(deadline);
                }
            }
        }
    }
}
