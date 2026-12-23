package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.junit.jupiter.api.Test;

/** Unit verification for MAINTENANCE_GATE capability advertisement in RegistryPublication (17-6A.5). */
class RegistryMaintenanceCapabilityTest {

    @Test
    void advertisesMaintenanceGateOnlyWhenSupplierReportsActiveAndNeverQueriesDatabase() {
        DataSource source = mock(DataSource.class);
        EventSink sink = mock(EventSink.class);
        DbClock clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
        TelemetryRunIdentity identity = new TelemetryRunIdentity("cap-test", TelemetryRunIdentity.Kind.DEV, "1.0-test");
        RegistryPublication publication = new RegistryPublication(
                source, clock, identity, sink,
                Duration.ofSeconds(15), Duration.ofSeconds(60), Duration.ofSeconds(60),
                2, 500, 5);
        try {
            assertThat(publication.capabilities(null)).doesNotContain(MaintenanceGateSupport.CAPABILITY);

            AtomicBoolean active = new AtomicBoolean(false);
            publication.setMaintenanceGate(active::get);
            assertThat(publication.capabilities(null)).doesNotContain(MaintenanceGateSupport.CAPABILITY);

            active.set(true);
            assertThat(publication.capabilities(null))
                    .contains("INSTANCE_HEARTBEAT")
                    .contains(MaintenanceGateSupport.CAPABILITY);

            active.set(false);
            assertThat(publication.capabilities(null)).doesNotContain(MaintenanceGateSupport.CAPABILITY);

            publication.setMaintenanceGate(null);
            assertThat(publication.capabilities(null)).doesNotContain(MaintenanceGateSupport.CAPABILITY);
        } finally {
            publication.destroy();
        }
        verifyNoInteractions(source, sink);
    }
}
