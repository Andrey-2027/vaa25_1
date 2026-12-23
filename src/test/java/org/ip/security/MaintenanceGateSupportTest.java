package org.ip.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.ipro.telemetry.api.MaintenanceGateSupport;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.ipro.telemetry.core.MaintenancePolicyServiceImpl;
import org.ipro.telemetry.core.NoopEventSink;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.core.userdetails.User;

/**
 * Unit and fast H2 checks for 17-6A.5:
 * <ul>
 *   <li>{@code MAINTENANCE_GATE} requires both security chains wired, enabled flag, and enabled gate.</li>
 *   <li>P38: disabled maintenance on a schema without {@code diag_maintenance} makes zero queries to it
 *       and does not advertise {@code MAINTENANCE_GATE}.</li>
 *   <li>Publisher never reads {@code diag_maintenance} even when {@code MAINTENANCE_GATE} is active.</li>
 *   <li>Admission gate works with {@code registry.enabled=false} (no publisher) and fails closed if policy is unavailable.</li>
 * </ul>
 */
class MaintenanceGateSupportTest {

    @Test
    void registrationRequiresFlagEnabledGateAndBothChainsWired() {
        MaintenanceAdmissionGate enabledGate = mock(MaintenanceAdmissionGate.class);
        when(enabledGate.enabled()).thenReturn(true);
        MaintenanceAdmissionGate disabledGate = mock(MaintenanceAdmissionGate.class);
        when(disabledGate.enabled()).thenReturn(false);

        var reg = new MaintenanceGateRegistration(providerOf(enabledGate), true);
        assertThat(reg.isActive()).isFalse();

        reg.markVaadinChainWired();
        assertThat(reg.isVaadinChainWired()).isTrue();
        assertThat(reg.isBasicChainWired()).isFalse();
        assertThat(reg.isActive()).isFalse();

        reg.markBasicChainWired();
        assertThat(reg.isBasicChainWired()).isTrue();
        assertThat(reg.isActive()).isTrue();

        var disabledFlag = new MaintenanceGateRegistration(providerOf(enabledGate), false);
        disabledFlag.markVaadinChainWired();
        disabledFlag.markBasicChainWired();
        assertThat(disabledFlag.isActive()).isFalse();

        var disabledGateReg = new MaintenanceGateRegistration(providerOf(disabledGate), true);
        disabledGateReg.markVaadinChainWired();
        disabledGateReg.markBasicChainWired();
        assertThat(disabledGateReg.isActive()).isFalse();

        var missingGateReg = new MaintenanceGateRegistration(providerOf(null), true);
        missingGateReg.markVaadinChainWired();
        missingGateReg.markBasicChainWired();
        assertThat(missingGateReg.isActive()).isFalse();
    }

    @Test
    void h2P38DisabledMaintenanceHasNoTableAccessAndNoCapabilityAndPublisherNeverReadsPolicy() throws Exception {
        String url = "jdbc:h2:mem:maint_cap_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var raw = new DriverManagerDataSource(url, "sa", "");
        try (Connection migration = raw.getConnection()) {
            new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"))
                    .populate(migration);
            var executedSql = new CopyOnWriteArrayList<String>();
            DataSource spySource = recording(raw, executedSql);
            JdbcTemplate jdbc = new JdbcTemplate(raw);
            DbClock clock = new DbClock(spySource, Duration.ofMinutes(1), Duration.ofSeconds(2), 2);

            // 1) Disabled profile on schema WITHOUT diag_maintenance (P38)
            var disabledPolicy = admission(new MaintenancePolicyServiceImpl(
                    new JdbcTemplate(spySource), clock, NoopEventSink.INSTANCE, false, 2, 500, 5));
            var disabledReg = new MaintenanceGateRegistration(providerOf(disabledPolicy), false);
            disabledReg.markVaadinChainWired();
            disabledReg.markBasicChainWired();

            var checksDisabled = new MaintenancePostAuthenticationChecks(providerOf(disabledPolicy), false);
            checksDisabled.check(User.withUsername("alice").password("p").authorities("ROLE_USER").build());

            var idOff = new TelemetryRunIdentity("p38-off", TelemetryRunIdentity.Kind.DEV, "test");
            var pubOff = new RegistryPublication(
                    spySource, clock, idOff, NoopEventSink.INSTANCE,
                    Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofSeconds(1),
                    2, 500, 5, null, Duration.ofDays(7), new LocalPresenceRegistry(clock));
            pubOff.setMaintenanceGate(disabledReg::isActive);
            try {
                pubOff.start();
                String capsOff = awaitCapabilities(jdbc, UUID.fromString(idOff.origin().runId()));
                assertThat(capsOff).contains("INSTANCE_HEARTBEAT").doesNotContain(MaintenanceGateSupport.CAPABILITY);
            } finally {
                pubOff.destroy();
            }
            assertThat(executedSql).noneMatch(sql -> sql.toLowerCase().contains("diag_maintenance"));

            // 2) Active registration still never causes RegistryPublication to query diag_maintenance (table still absent!)
            // Both test publishers share this process's runId. Reset the fixture row after STOPPED.
            jdbc.update("DELETE FROM diag_instance WHERE run_id=?", UUID.fromString(idOff.origin().runId()));
            var enabledPolicy = admission(new MaintenancePolicyServiceImpl(
                    new JdbcTemplate(spySource), clock, NoopEventSink.INSTANCE, true, 2, 500, 5));
            var enabledReg = new MaintenanceGateRegistration(providerOf(enabledPolicy), true);
            enabledReg.markVaadinChainWired();
            enabledReg.markBasicChainWired();

            executedSql.clear();
            var idOn = new TelemetryRunIdentity("cap-on", TelemetryRunIdentity.Kind.DEV, "test");
            var pubOn = new RegistryPublication(
                    spySource, clock, idOn, NoopEventSink.INSTANCE,
                    Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofSeconds(1),
                    2, 500, 5, null, Duration.ofDays(7), new LocalPresenceRegistry(clock));
            pubOn.setMaintenanceGate(enabledReg::isActive);
            try {
                pubOn.start();
                String capsOn = awaitCapabilities(jdbc, UUID.fromString(idOn.origin().runId()));
                assertThat(capsOn).contains(MaintenanceGateSupport.CAPABILITY);
            } finally {
                pubOn.destroy();
            }
            assertThat(executedSql).noneMatch(sql -> sql.toLowerCase().contains("diag_maintenance"));

            // 3) Admission works without any RegistryPublication and fails closed when policy table is missing.
            var checksEnabled = new MaintenancePostAuthenticationChecks(providerOf(enabledPolicy), true);
            assertThatThrownBy(() -> checksEnabled.check(
                    User.withUsername("alice").password("p").authorities("ROLE_USER").build()))
                    .isInstanceOfSatisfying(MaintenanceLoginBlockedException.class,
                            ex -> assertThat(ex.isPolicyUnavailable()).isTrue());

            // Confirmed admin still passes without reading the missing table.
            checksEnabled.check(User.withUsername("admin").password("p").authorities("ROLE_ADMIN").build());

            // Create table and switch to LOGIN_BLOCKED -> non-admin blocked with reason even with registry off.
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-maintenance-h2.sql")).populate(migration);
            jdbc.update("UPDATE diag_maintenance SET mode=?, version=2, changed_by='admin', reason=? WHERE policy_id=1",
                    Mode.LOGIN_BLOCKED.name(), "Регламент без реестра");
            assertThatThrownBy(() -> checksEnabled.check(
                    User.withUsername("alice").password("p").authorities("ROLE_USER").build()))
                    .isInstanceOfSatisfying(MaintenanceLoginBlockedException.class, ex -> {
                        assertThat(ex.isPolicyUnavailable()).isFalse();
                        assertThat(ex.reason()).isEqualTo("Регламент без реестра");
                    });
        }
    }

    private static String awaitCapabilities(JdbcTemplate jdbc, UUID runId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> rows = jdbc.queryForList(
                    "SELECT capabilities FROM diag_instance WHERE run_id = ?", String.class, runId);
            if (!rows.isEmpty()) {
                return rows.getFirst();
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Instance row was not published for " + runId);
    }

    private static DataSource recording(DataSource delegate, List<String> sqlLog) {
        return new DelegatingDataSource(delegate) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection target = super.getConnection();
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            if ((method.getName().equals("prepareStatement") || method.getName().equals("prepareCall"))
                                    && args != null && args.length > 0 && args[0] instanceof String sql) {
                                sqlLog.add(sql);
                            }
                            try {
                                return method.invoke(target, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
            }
        };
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

    private static MaintenanceAdmissionGate admission(MaintenancePolicyServiceImpl service) {
        return new MaintenanceAdmissionGate() {
            @Override public boolean enabled() { return service.enabled(); }
            @Override public Decision check(boolean admin) { return service.check(admin); }
        };
    }
}
