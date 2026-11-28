package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.ipro.telemetry.api.AggregateStats;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.OperationDetails.Origin;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PerfCounterStoreTest {

    @Test
    void allRootExecutionsContributeEvenWhenDetailedEventsAreDiscarded() {
        var store = new PerfCounterStore(60);
        var journal = mock(EventSink.class);
        var context = new OperationContext(store, () -> "tester", new SlowOperationHandler(200, 500, 5, journal), 500);
        for (int index = 0; index < 100; index++) {
            var root = (Operation) context.beginFrame("listPage:Nomenclature");
            if (index == 98) {
                for (int repeat = 0; repeat < 5; repeat++) {
                    root.countSql("select");
                }
            }
            context.endFrame(root, index < 12 ? 500_000_000 : 499_999_999,
                    index == 99 ? new IllegalStateException("controlled") : null);
        }

        var row = store.flushWindow().snapshots().getFirst();
        assertThat(row.scope()).isEqualTo("listPage");
        assertThat(row.count()).isEqualTo(100);
        assertThat(row.slowCount()).isEqualTo(12);
        assertThat(row.errorCount()).isEqualTo(1);
        assertThat(row.thresholdMs()).isEqualTo(500);
        assertThat(100.0 * row.slowCount() / row.count()).isEqualTo(12.0);
        verify(journal, times(13)).accept(any());
        verify(journal).acceptDurable(any());
    }

    @Test
    void scopesAndOwnTimeAreSeparatedAndZeroDurationIsCounted() {
        var store = new PerfCounterStore(60);
        var context = new OperationContext(store, () -> "tester", operation -> {}, 500);
        try (var action = context.beginOperation("Example.read")) {
            var service = context.beginFrame("Example.read");
            var child = context.beginFrame("Example.child");
            context.recordJdbc(service, 150_000_000);
            context.endFrame(child, 10_000_000, null);
            context.endFrame(service, 400_000_000, null);
            context.endFrame(context.currentOperation(), 600_000_000, null);
        }
        store.record(PerfCounterStore.Scope.SERVICE, "zero", 0, 0L, false);

        var rows = new HashMap<String, PerfCounterStore.CounterSnapshot>();
        store.flushWindow().snapshots().forEach(row -> rows.put(row.key(), row));
        assertThat(rows).containsOnlyKeys("action:Example.read", "service:Example.read", "service:Example.child",
                "sql:Example.read", "service:zero");
        assertThat(rows.get("action:Example.read").totalMs()).isEqualTo(600);
        assertThat(rows.get("service:Example.read").ownTotalMs()).isEqualTo(390);
        assertThat(rows.get("service:Example.child").ownTotalMs()).isEqualTo(10);
        assertThat(rows.get("sql:Example.read").slowCount()).isEqualTo(1);
        assertThat(rows.get("sql:Example.read").errorCount()).isNull();
        assertThat(rows.get("service:zero").count()).isEqualTo(1);
    }

    @Test
    void concurrentRecordsAppearInExactlyOneWindow() throws Exception {
        var ticks = new AtomicLong();
        var store = new PerfCounterStore(1, 200, 500, 100, Clock.systemUTC(), ticks::get);
        var start = new CountDownLatch(1);
        List<PerfCounterStore.WindowSnapshot> rolled;
        try (var workers = Executors.newFixedThreadPool(5)) {
            var writers = new ArrayList<java.util.concurrent.Future<?>>();
            for (int worker = 0; worker < 4; worker++) {
                writers.add(workers.submit(() -> {
                    start.await();
                    for (int call = 0; call < 8_000; call++) {
                        store.record(PerfCounterStore.Scope.SERVICE, "Shared", 1_000_000, 1_000_000L, false);
                    }
                    return null;
                }));
            }
            var rotations = workers.submit(() -> {
                start.await();
                var windows = new ArrayList<PerfCounterStore.WindowSnapshot>();
                for (int window = 0; window < 200; window++) {
                    ticks.addAndGet(TimeUnit.SECONDS.toNanos(1));
                    windows.add(store.rollWindow());
                }
                return windows;
            });
            start.countDown();
            for (var writer : writers) {
                writer.get(10, TimeUnit.SECONDS);
            }
            rolled = rotations.get(10, TimeUnit.SECONDS);
        }
        rolled.add(store.flushWindow());
        var total = rolled.stream().flatMap(window -> window.snapshots().stream())
                .mapToLong(PerfCounterStore.CounterSnapshot::count).sum();
        assertThat(total).isEqualTo(32_000);
        assertThat(store.flushWindow().snapshots()).isEmpty();
    }

    @Test
    void closeWritesThePartialWindowOnceAndFlushesTheSink() {
        var clock = Clock.fixed(Instant.parse("2026-11-28T04:00:00Z"), ZoneOffset.UTC);
        var store = new PerfCounterStore(60, 200, 500, 100, clock, () -> 0);
        var sink = mock(EventSink.class);
        var reporter = new WindowReporter(store, 60, sink, new Origin("test", "run-1", "build-1"));
        store.record(PerfCounterStore.Scope.SERVICE, "close", 1_000_000, null, false);
        assertThat(store.rollWindow()).isNull();
        reporter.close();
        reporter.close();

        var rows = ArgumentCaptor.forClass(AggregateStats.class);
        var publication = org.mockito.Mockito.inOrder(sink);
        publication.verify(sink).acceptStats(rows.capture());
        publication.verify(sink).flush();
        verify(sink).acceptStats(any());
        var row = rows.getValue();
        assertThat(row.partialWindow()).isTrue();
        assertThat(row.windowStart()).isEqualTo(clock.instant());
        assertThat(row.windowEnd()).isEqualTo(clock.instant());
        assertThat(row.metricsVersion()).isEqualTo(1);
        assertThat(row.instanceId()).isEqualTo("test");
        assertThat(row.runId()).isEqualTo("run-1");
        assertThat(row.build()).isEqualTo("build-1");
    }
}
