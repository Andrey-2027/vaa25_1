package org.ip.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.Location;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.ip.views.login.LoginView;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.WebAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Unit checks for 17-6A.3 admission checks, ProviderManager non-bypass, Basic 503 entry point,
 * and one-shot LoginView error display.
 */
class MaintenanceAdmissionUnitTest {

    @AfterEach
    void cleanupRequestContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void preservesCredentialsExpiredCheckBeforeConsultingGate() {
        MaintenanceAdmissionGate gate = mock(MaintenanceAdmissionGate.class);
        when(gate.enabled()).thenReturn(true);
        var checks = new MaintenancePostAuthenticationChecks(providerOf(gate), true);

        UserDetails expired = User.withUsername("alice")
                .password("encoded")
                .credentialsExpired(true)
                .authorities("ROLE_USER")
                .build();

        assertThatThrownBy(() -> checks.check(expired))
                .isInstanceOf(CredentialsExpiredException.class);
        verifyNoInteractions(gate);
    }

    @Test
    void skipsPolicyReadWhenDisabledOrConfirmedRoleAdmin() {
        MaintenanceAdmissionGate disabledGate = mock(MaintenanceAdmissionGate.class);
        when(disabledGate.enabled()).thenReturn(false);
        var disabledChecks = new MaintenancePostAuthenticationChecks(providerOf(disabledGate), false);
        disabledChecks.check(user("alice", "ROLE_USER"));
        verifyNoInteractions(disabledGate);
        when(disabledGate.enabled()).thenReturn(true);
        disabledChecks.check(user("alice", "ROLE_USER"));
        verifyNoInteractions(disabledGate);

        MaintenanceAdmissionGate enabledGate = mock(MaintenanceAdmissionGate.class);
        when(enabledGate.enabled()).thenReturn(true);
        var enabledChecks = new MaintenancePostAuthenticationChecks(providerOf(enabledGate), true);
        enabledChecks.check(user("admin", "ROLE_ADMIN"));
        verifyNoInteractions(enabledGate);
    }

    @Test
    void enabledAdmissionRejectsDisabledGate() {
        MaintenanceAdmissionGate gate = mock(MaintenanceAdmissionGate.class);
        when(gate.enabled()).thenReturn(false);
        var checks = new MaintenancePostAuthenticationChecks(providerOf(gate), true);
        assertThatThrownBy(() -> checks.check(user("alice", "ROLE_USER")))
                .isInstanceOf(MaintenanceLoginBlockedException.class);
        org.mockito.Mockito.verify(gate, org.mockito.Mockito.never()).check(false);
    }

    @Test
    void basicResponsePreservesQuotedAndControlCharacters() throws Exception {
        String reason = "Обновление \"БД\" \\ путь\nновая строка\t🧪";
        var response = new MockHttpServletResponse();
        new MaintenanceBasicAuthenticationEntryPoint().commence(
                new MockHttpServletRequest(), response, MaintenanceLoginBlockedException.blocked(reason));
        var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertThat(json.path("reason").asText()).isEqualTo(reason);
    }

    @Test
    void nonPrefixAdminAuthorityDoesNotBypassPolicyCheck() {
        MaintenanceAdmissionGate gate = mock(MaintenanceAdmissionGate.class);
        when(gate.enabled()).thenReturn(true);
        when(gate.check(false)).thenReturn(MaintenanceAdmissionGate.Decision.blocked("Регламентные работы"));

        var checks = new MaintenancePostAuthenticationChecks(providerOf(gate), true);
        assertThatThrownBy(() -> checks.check(user("fake-admin", "ADMIN")))
                .isInstanceOfSatisfying(MaintenanceLoginBlockedException.class, ex -> {
                    assertThat(ex.isPolicyUnavailable()).isFalse();
                    assertThat(ex.reason()).isEqualTo("Регламентные работы");
                });
        verify(gate).check(false);
    }

    @Test
    void failsClosedWhenEnabledButGateBeanIsAbsent() {
        var checks = new MaintenancePostAuthenticationChecks(providerOf(null), true);

        // Confirmed admin still passes without a gate bean.
        checks.check(user("admin", "ROLE_ADMIN"));

        assertThatThrownBy(() -> checks.check(user("alice", "ROLE_USER")))
                .isInstanceOfSatisfying(MaintenanceLoginBlockedException.class, ex -> {
                    assertThat(ex.isPolicyUnavailable()).isTrue();
                    assertThat(ex.reason()).isNull();
                    assertThat(ex.userMessage()).isEqualTo(MaintenanceLoginBlockedException.UNAVAILABLE_MESSAGE);
                });
    }

    @Test
    void secondProviderAndParentManagerCannotBypassMaintenanceDenial() {
        var encoder = new BCryptPasswordEncoder();
        var users = new InMemoryUserDetailsManager(
                User.withUsername("alice")
                        .password(encoder.encode("secret"))
                        .authorities("ROLE_USER")
                        .build());

        MaintenanceAdmissionGate gate = mock(MaintenanceAdmissionGate.class);
        when(gate.enabled()).thenReturn(true);
        when(gate.check(false)).thenReturn(MaintenanceAdmissionGate.Decision.blocked("Плановое обновление"));

        var dao = new DaoAuthenticationProvider(users);
        dao.setPasswordEncoder(encoder);
        dao.setPostAuthenticationChecks(new MaintenancePostAuthenticationChecks(providerOf(gate), true));

        AtomicBoolean fallbackCalled = new AtomicBoolean();
        AuthenticationProvider permissiveFallback = new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication authentication) {
                fallbackCalled.set(true);
                return UsernamePasswordAuthenticationToken.authenticated(
                        authentication.getName(), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
            }

            @Override
            public boolean supports(Class<?> authentication) {
                return true;
            }
        };

        AtomicBoolean parentCalled = new AtomicBoolean();
        AuthenticationManager permissiveParent = authentication -> {
            parentCalled.set(true);
            return UsernamePasswordAuthenticationToken.authenticated(
                    authentication.getName(), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        };

        var manager = new ProviderManager(List.of(dao, permissiveFallback), permissiveParent);

        // Wrong password fails with BadCredentialsException without consulting the gate.
        assertThatThrownBy(() -> new ProviderManager(List.of(dao)).authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated("alice", "wrong")))
                .isInstanceOf(BadCredentialsException.class);
        verifyNoInteractions(gate);

        // Valid password fails with MaintenanceLoginBlockedException and never falls through.
        assertThatThrownBy(() -> manager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated("alice", "secret")))
                .isInstanceOf(MaintenanceLoginBlockedException.class);
        assertThat(fallbackCalled.get()).isFalse();
        assertThat(parentCalled.get()).isFalse();
    }

    @Test
    void basicEntryPointReturns503ForMaintenanceAnd401ForBadCredentials() throws Exception {
        var entryPoint = new MaintenanceBasicAuthenticationEntryPoint();

        MockHttpServletRequest reqBlocked = new MockHttpServletRequest("POST", "/api/report-jpql/preview");
        MockHttpServletResponse resBlocked = new MockHttpServletResponse();
        entryPoint.commence(reqBlocked, resBlocked,
                MaintenanceLoginBlockedException.blocked("Обновление \"схемы\""));
        assertThat(resBlocked.getStatus()).isEqualTo(503);
        assertThat(resBlocked.getHeader("WWW-Authenticate")).isNull();
        assertThat(resBlocked.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(resBlocked.getContentAsString(StandardCharsets.UTF_8))
                .contains("MAINTENANCE_LOGIN_BLOCKED")
                .contains("Обновление \\\"схемы\\\"");

        MockHttpServletRequest reqUnavailable = new MockHttpServletRequest("POST", "/api/report-jpql/preview");
        MockHttpServletResponse resUnavailable = new MockHttpServletResponse();
        entryPoint.commence(reqUnavailable, resUnavailable, MaintenanceLoginBlockedException.unavailable());
        assertThat(resUnavailable.getStatus()).isEqualTo(503);
        assertThat(resUnavailable.getContentAsString(StandardCharsets.UTF_8))
                .contains("MAINTENANCE_UNAVAILABLE")
                .doesNotContain("SQL")
                .doesNotContain("diag_maintenance");

        MockHttpServletRequest reqBad = new MockHttpServletRequest("POST", "/api/report-jpql/preview");
        MockHttpServletResponse resBad = new MockHttpServletResponse();
        entryPoint.commence(reqBad, resBad, new BadCredentialsException("Bad credentials"));
        assertThat(resBad.getStatus()).isEqualTo(401);
        assertThat(resBad.getHeader("WWW-Authenticate")).startsWith("Basic ");
    }

    @Test
    void loginViewShowsMaintenanceReasonOnceAndDoesNotLeakToNextAttempt() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login");
        request.getSession(true).setAttribute(
                WebAttributes.AUTHENTICATION_EXCEPTION,
                MaintenanceLoginBlockedException.blocked("Технические работы до 19:00"));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        LoginView view = new LoginView();
        BeforeEnterEvent errorEvent = mock(BeforeEnterEvent.class);
        when(errorEvent.getLocation()).thenReturn(new Location("login?error"));

        // 1) First entry with ?error shows maintenance reason and consumes session attribute.
        view.beforeEnter(errorEvent);
        assertThat(view.isLoginErrorVisible()).isTrue();
        assertThat(view.currentErrorTitle()).isEqualTo("Вход закрыт на обслуживание");
        assertThat(view.currentErrorMessage()).contains("Технические работы до 19:00");
        assertThat(request.getSession(false).getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION)).isNull();

        // 2) Subsequent ?error (e.g. bad password) resets to standard error text, never reusing stale maintenance reason.
        request.getSession(false).setAttribute(
                WebAttributes.AUTHENTICATION_EXCEPTION,
                new BadCredentialsException("Bad credentials"));
        view.beforeEnter(errorEvent);
        assertThat(view.isLoginErrorVisible()).isTrue();
        assertThat(view.currentErrorTitle()).isEqualTo("Login failed");
        assertThat(view.currentErrorMessage()).doesNotContain("Технические работы");

        // 3) Unavailable policy shows neutral message without SQL details.
        request.getSession(false).setAttribute(
                WebAttributes.AUTHENTICATION_EXCEPTION,
                MaintenanceLoginBlockedException.unavailable());
        view.beforeEnter(errorEvent);
        assertThat(view.isLoginErrorVisible()).isTrue();
        assertThat(view.currentErrorTitle()).isEqualTo("Вход временно недоступен");
        assertThat(view.currentErrorMessage()).isEqualTo(MaintenanceLoginBlockedException.UNAVAILABLE_MESSAGE);
        assertThat(request.getSession(false).getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION)).isNull();

        // 4) Navigating to /login without ?error clears error state and consumes any stale maintenance exception.
        request.getSession(false).setAttribute(
                WebAttributes.AUTHENTICATION_EXCEPTION,
                MaintenanceLoginBlockedException.unavailable());
        BeforeEnterEvent cleanEvent = mock(BeforeEnterEvent.class);
        when(cleanEvent.getLocation()).thenReturn(new Location("login"));
        view.beforeEnter(cleanEvent);
        assertThat(view.isLoginErrorVisible()).isFalse();
        assertThat(request.getSession(false).getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION)).isNull();
    }

    private static UserDetails user(String username, String... authorities) {
        return User.withUsername(username)
                .password("encoded")
                .authorities(authorities)
                .build();
    }

    private static ObjectProvider<MaintenanceAdmissionGate> providerOf(MaintenanceAdmissionGate gate) {
        return new ObjectProvider<>() {
            @Override public MaintenanceAdmissionGate getObject(Object... args) throws BeansException {
                if (gate == null) throw new IllegalStateException("absent");
                return gate;
            }
            @Override public MaintenanceAdmissionGate getIfAvailable() throws BeansException { return gate; }
            @Override public MaintenanceAdmissionGate getIfUnique() throws BeansException { return gate; }
            @Override public MaintenanceAdmissionGate getObject() throws BeansException { return getObject(new Object[0]); }
            @Override public Stream<MaintenanceAdmissionGate> stream() { return gate == null ? Stream.empty() : Stream.of(gate); }
        };
    }
}
