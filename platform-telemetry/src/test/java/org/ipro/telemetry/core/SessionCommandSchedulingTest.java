package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class SessionCommandSchedulingTest {
    @Test void jitterBackoffSaturatesAndSuccessfulEmptyCycleResetsDelayAndError() {
        var executor = executor();
        var scheduler = mock(ScheduledExecutorService.class);
        List<Runnable> tasks = new ArrayList<>();
        List<Long> delays = new ArrayList<>();
        when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS))).thenAnswer(call -> {
            tasks.add(call.getArgument(0)); delays.add(call.getArgument(1)); return mock(ScheduledFuture.class);
        });
        ReflectionTestUtils.setField(executor, "worker", scheduler);
        doThrow(new IllegalStateException("offline")).doThrow(new IllegalStateException("offline"))
                .doThrow(new IllegalStateException("offline")).doNothing()
                .when(executor).executeCycle(any(BooleanSupplier.class));
        try {
            executor.start(); executor.start();
            assertThat(tasks).hasSize(1); assertThat(delays.getFirst()).isBetween(0L, 99L);
            tasks.get(0).run(); assertThat(executor.lastError()).isNotNull();
            tasks.get(1).run(); tasks.get(2).run(); tasks.get(3).run();
            assertThat(delays.subList(1, delays.size())).containsExactly(200L, 400L, 450L, 100L);
            assertThat(executor.lastError()).isNull();
            Runnable old = tasks.get(4);
            executor.stop(); executor.start();
            int scheduled = tasks.size(); old.run();
            assertThat(tasks).hasSize(scheduled);
            executor.stop(); tasks.getLast().run(); assertThat(tasks).hasSize(scheduled);
        } finally { executor.destroy(); }
    }

    @Test void refusesBackoffSmallerThanInterval() {
        assertThatThrownBy(() -> new SessionCommandExecutor(mock(DataSource.class), mock(DbClock.class),
                mock(LocalPresenceRegistry.class), new TelemetryRunIdentity("test", TelemetryRunIdentity.Kind.DEV, "test"),
                Duration.ofSeconds(2), 1, 1, 2, 500, 5, null, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private SessionCommandExecutor executor() {
        return spy(new SessionCommandExecutor(mock(DataSource.class), mock(DbClock.class), mock(LocalPresenceRegistry.class),
                new TelemetryRunIdentity("test", TelemetryRunIdentity.Kind.DEV, "test"), Duration.ofMillis(100),
                1, 1, 2, 500, 5, null, Duration.ofMillis(450)));
    }
}
