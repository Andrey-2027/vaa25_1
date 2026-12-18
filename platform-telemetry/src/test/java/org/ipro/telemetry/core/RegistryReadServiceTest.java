package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.ipro.telemetry.api.RegistryReader;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class RegistryReadServiceTest {
    @Test
    void everyReadRejectsMissingAnonymousAndNonAdminBeforeDatasourceEvenWhenDisabled() {
        var source = mock(DataSource.class);
        var clock = mock(DbClock.class);
        var previous = SecurityContextHolder.getContext();
        var admin = List.of(new SimpleGrantedAuthority("ROLE_ADMIN"));
        List<Authentication> denied = new ArrayList<>();
        denied.add(null);
        var unauthenticated = new UsernamePasswordAuthenticationToken("user", "unused", admin);
        unauthenticated.setAuthenticated(false);
        denied.add(unauthenticated);
        denied.add(new AnonymousAuthenticationToken("test", "anonymousUser", admin));
        denied.add(new UsernamePasswordAuthenticationToken("anonymousUser", "unused", admin));
        denied.add(new UsernamePasswordAuthenticationToken("user", "unused", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        try {
            for (boolean enabled : List.of(true, false)) {
                var reader = service(source, clock, enabled, 5000);
                for (var auth : denied) {
                    var context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(auth);
                    SecurityContextHolder.setContext(context);
                    assertThatThrownBy(() -> reader.read(RegistryReader.Request.current())).isInstanceOf(AccessDeniedException.class);
                    assertThatThrownBy(() -> reader.read(RegistryReader.Request.retained(Instant.EPOCH, Instant.EPOCH.plusSeconds(1))))
                            .isInstanceOf(AccessDeniedException.class);
                    assertThatThrownBy(() -> reader.read(null)).isInstanceOf(AccessDeniedException.class);
                }
            }
            verifyNoInteractions(source, clock);
        } finally { SecurityContextHolder.setContext(previous); }
    }

    @Test
    void disabledIsDistinctFromEmptyAndDoesNotInspectSchema() {
        var source = mock(DataSource.class);
        var clock = mock(DbClock.class);
        var previous = SecurityContextHolder.getContext();
        try {
            admin();
            var snapshot = service(source, clock, false, 5000).read(RegistryReader.Request.current());
            assertThat(snapshot.availability()).isEqualTo(RegistryReader.Availability.DISABLED);
            assertThat(snapshot.readAt()).isNull();
            assertThat(snapshot.instances()).isEmpty();
            assertThat(snapshot.sessions()).isEmpty();
            assertThat(snapshot.userCount()).isZero();
            verifyNoInteractions(source, clock);
        } finally { SecurityContextHolder.setContext(previous); }
    }

    @Test
    void retainedPeriodMustBeExplicitAndNonempty() {
        assertThatThrownBy(() -> RegistryReader.Request.retained(null, Instant.EPOCH)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RegistryReader.Request.retained(Instant.EPOCH, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RegistryReader.Request.retained(Instant.EPOCH, Instant.EPOCH)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RegistryReader.Request.retained(Instant.EPOCH.plusSeconds(1), Instant.EPOCH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegistryReader.Request(RegistryReader.Mode.CURRENT, Instant.EPOCH, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rowBudgetAndTimeoutsCannotBeUnbounded() {
        var source = mock(DataSource.class);
        var clock = mock(DbClock.class);
        for (int limit : List.of(-1, 0, 5001, Integer.MAX_VALUE)) {
            assertThatThrownBy(() -> service(source, clock, true, limit)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new RegistryReadService(source, clock, true, Duration.ZERO, 10, 2, 500, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RegistryReadService(source, clock, true, Duration.ofHours(12), 10, 2, 500, 1))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(source, clock);
    }

    @Test
    void unavailableDatabaseIsAnErrorRatherThanAnEmptySnapshot() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException("offline", "08006"));
        var clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
        var previous = SecurityContextHolder.getContext();
        try {
            admin();
            assertThatThrownBy(() -> service(source, clock, true, 10).read(RegistryReader.Request.current()))
                    .isInstanceOf(DataAccessException.class);
        } finally { SecurityContextHolder.setContext(previous); }
    }

    @Test
    void unsupportedProductDoesNotFallBackToPostgresqlOrInspectRegistryTables() throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("Microsoft SQL Server");
        when(metadata.getDatabaseProductVersion()).thenReturn("not accepted");
        var clock = new DbClock(source, Duration.ofSeconds(60), Duration.ofSeconds(2), 2);
        var previous = SecurityContextHolder.getContext();
        try {
            admin();
            assertThatThrownBy(() -> service(source, clock, true, 10).read(RegistryReader.Request.current()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Unsupported database for registry read");
            verify(connection, never()).createStatement();
            verify(connection, never()).prepareStatement(anyString());
        } finally { SecurityContextHolder.setContext(previous); }
    }

    private static RegistryReadService service(DataSource source, DbClock clock, boolean enabled, int limit) {
        return new RegistryReadService(source, clock, enabled, Duration.ofHours(12), limit, 2, 500, 5);
    }

    private static void admin() {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken("admin", "unused",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context);
    }
}
