package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.ipro.telemetry.core.Operation;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.SqlTimingBridge;
import org.junit.jupiter.api.Test;

class TelemetryOriginTest {

    @Test
    void installationIsStableAcrossStartsButEachStartAndOperationHaveTheirOwnIds() {
        OperationContext previous = SqlTimingBridge.operationContext();
        try {
            TelemetryProperties properties = new TelemetryProperties();
            properties.setAppName("standalone");
            properties.setBuild("");
            var firstBoot = new TelemetryAutoConfiguration(properties);
            OperationContext first = firstBoot.operationContext(new PerfCounterStore(60),
                    () -> "admin", operation -> { });
            Operation a = (Operation) first.beginFrame("first");
            first.endFrame(a, 1_000_000, null);
            Operation b = (Operation) first.beginFrame("second");
            first.endFrame(b, 1_000_000, null);

            var secondBoot = new TelemetryAutoConfiguration(properties);
            OperationContext second = secondBoot.operationContext(new PerfCounterStore(60),
                    () -> "admin", operation -> { });
            Operation c = (Operation) second.beginFrame("after-restart");
            second.endFrame(c, 1_000_000, null);

            assertThat(a.getOrigin().instanceId()).isEqualTo("standalone");
            assertThat(c.getOrigin().instanceId()).isEqualTo(a.getOrigin().instanceId());
            assertThat(b.getOrigin().runId()).isEqualTo(a.getOrigin().runId());
            assertThat(c.getOrigin().runId()).isNotEqualTo(a.getOrigin().runId());
            assertThat(b.getOperationId()).isNotEqualTo(a.getOperationId());
            assertThat(a.getOrigin().build()).isNull();
        } finally {
            SqlTimingBridge.setOperationContext(previous);
        }
    }
}
