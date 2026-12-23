package org.ipro.telemetry.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;

/** Verifies TelemetryAutoConfiguration maintenanceGatePublicationSupport wiring without DB access (17-6A.5). */
class MaintenanceGateCapabilityTest {

    private final DataSource source = mock(DataSource.class);
    private final EventSink sink = mock(EventSink.class);
    private final DbClock clock = new DbClock(source, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);
    private final TelemetryRunIdentity identity =
            new TelemetryRunIdentity("auto-cap-test", TelemetryRunIdentity.Kind.DEV, "1.0-test");
    private final TelemetryAutoConfiguration config = new TelemetryAutoConfiguration(new TelemetryProperties());

    @Test
    void advertisesCapabilityOnlyWhenBothSupportAndAdmissionGateAreActive() throws Exception {
        RegistryPublication publication = new RegistryPublication(
                source, clock, identity, sink,
                Duration.ofSeconds(15), Duration.ofSeconds(60), Duration.ofSeconds(60),
                2, 500, 5);
        try {
            AtomicBoolean supportActive = new AtomicBoolean(false);
            AtomicBoolean gateEnabled = new AtomicBoolean(false);
            MaintenanceGateSupport support = supportActive::get;
            MaintenanceAdmissionGate gate = new MaintenanceAdmissionGate() {
                @Override public boolean enabled() { return gateEnabled.get(); }
                @Override public Decision check(boolean admin) {
                    throw new AssertionError("Registry capability wiring must never execute admission check");
                }
            };

            // 1) Missing support bean -> capability stays off.
            config.maintenanceGatePublicationSupport(publication, providerOf(null), providerOf(gate))
                    .afterSingletonsInstantiated();
            gateEnabled.set(true);
            assertThat(capabilitiesOf(publication)).doesNotContain(MaintenanceGateSupport.CAPABILITY);

            // 2) Support present but inactive -> capability stays off.
            config.maintenanceGatePublicationSupport(publication, providerOf(support), providerOf(gate))
                    .afterSingletonsInstantiated();
            assertThat(capabilitiesOf(publication)).doesNotContain(MaintenanceGateSupport.CAPABILITY);

            // 3) Support active but admission gate disabled -> capability stays off.
            supportActive.set(true);
            gateEnabled.set(false);
            assertThat(capabilitiesOf(publication)).doesNotContain(MaintenanceGateSupport.CAPABILITY);

            // 4) Both active -> MAINTENANCE_GATE advertised without any DB call.
            gateEnabled.set(true);
            assertThat(capabilitiesOf(publication)).contains(MaintenanceGateSupport.CAPABILITY);

            // 5) Missing admission gate bean -> capability stays off.
            config.maintenanceGatePublicationSupport(publication, providerOf(support), providerOf(null))
                    .afterSingletonsInstantiated();
            assertThat(capabilitiesOf(publication)).doesNotContain(MaintenanceGateSupport.CAPABILITY);
        } finally {
            publication.destroy();
        }
        verifyNoInteractions(source, sink);
    }

    private static String capabilitiesOf(RegistryPublication publication) throws Exception {
        Method method = RegistryPublication.class.getDeclaredMethod(
                "capabilities", org.ipro.telemetry.core.AsyncEventSink.SinkState.class);
        method.setAccessible(true);
        return (String) method.invoke(publication, new Object[] {null});
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) throws BeansException {
                if (instance == null) throw new IllegalStateException("absent");
                return instance;
            }
            @Override public T getIfAvailable() throws BeansException { return instance; }
            @Override public T getIfUnique() throws BeansException { return instance; }
            @Override public T getObject() throws BeansException { return getObject(new Object[0]); }
            @Override public Stream<T> stream() { return instance == null ? Stream.empty() : Stream.of(instance); }
        };
    }
}
