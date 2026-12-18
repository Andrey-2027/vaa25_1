package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.ipro.telemetry.api.SessionTerminationService.*;
import org.ipro.telemetry.api.SessionKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class SessionRevocationTest {
    private static final Instant NOW=Instant.parse("2026-12-14T09:00:00Z");
    private final UUID owner=UUID.randomUUID(), first=UUID.randomUUID(), second=UUID.randomUUID();
    private final LocalPresenceRegistry presence=new LocalPresenceRegistry();
    private final DbClock clock=mock(DbClock.class);
    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); RequestContextHolder.resetRequestAttributes(); }
    private Command command(UUID key) { return new Command(UUID.randomUUID(),1,new Target(owner,key,"alice"),"operator",null,"reason",NOW,NOW.plusSeconds(180),State.PENDING,null,null,null,null); }
    private void fresh(Instant now) { when(clock.reading()).thenReturn(new DbClock.Reading(DbClock.Quality.SYNCED,now,null,null,null,null)); }

    @Test void selectedLoginIsRevokedOnceAndReceiptOutlivesLogoutAndItsDeadline() {
        fresh(NOW); presence.login(first,"alice",()->true); presence.login(second,"alice",()->true);
        Command command=command(first); var receipt=presence.terminate(command,owner,clock,1);
        assertThat(receipt.state()).isEqualTo(State.DONE); assertThat(receipt.code()).isEqualTo("REVOKED");
        assertThat(presence.admit(first)).isFalse(); assertThat(presence.admit(second)).isTrue();
        fresh(NOW.plusSeconds(200)); assertThat(presence.terminate(command,owner,clock,1)).isSameAs(receipt);
        presence.logout(first); assertThat(presence.unconfirmedTerminations()).containsExactly(receipt);
        presence.login(first,"alice",()->true); assertThat(presence.hasSession(first,"alice")).isFalse();
        assertThat(presence.terminate(command(second),owner,clock,1)).isNull();
        assertThat(presence.admit(second)).isTrue();
        presence.confirmTermination(receipt); assertThat(presence.unconfirmedTerminations()).isEmpty();
        UUID newLogin=UUID.randomUUID(); presence.login(newLogin,"alice",()->true); assertThat(presence.admit(newLogin)).isTrue();
    }
    @Test void expiryUnknownTimeUnknownProtocolAndWrongGenerationNeverRevokeTheLogin() {
        presence.login(first,"alice",()->true); fresh(NOW.plusSeconds(180));
        assertThat(presence.terminate(command(first),owner,clock,8).state()).isEqualTo(State.EXPIRED);
        assertThat(presence.admit(first)).isTrue(); fresh(NOW);
        var old=command(first); var unknown=new Command(old.commandId(),99,old.target(),old.requestedBy(),null,old.reason(),NOW,old.expiresAt(),State.PENDING,null,null,null,null);
        assertThat(presence.terminate(unknown,owner,clock,8).state()).isEqualTo(State.UNSUPPORTED);
        var absent=presence.terminate(command(UUID.randomUUID()),owner,clock,8);
        assertThat(absent.state()).isEqualTo(State.DONE); assertThat(absent.code()).isEqualTo("NOT_FOUND");
        var mismatch=new Command(UUID.randomUUID(),1,new Target(owner,first,"Alice"),"operator",null,"reason",NOW,NOW.plusSeconds(180),State.PENDING,null,null,null,null);
        assertThat(presence.terminate(mismatch,owner,clock,8).state()).isEqualTo(State.FAILED);
        assertThat(presence.admit(first)).isTrue();
        when(clock.reading()).thenReturn(new DbClock.Reading(DbClock.Quality.STALE,NOW,null,null,null,null));
        assertThat(presence.terminate(command(first),owner,clock,8)).isNull(); assertThat(presence.admit(first)).isTrue();
        assertThatThrownBy(()->presence.terminate(command(first),UUID.randomUUID(),clock,8)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void aRequestAdmittedBeforeRevocationFinishesAndSubsequentRequestsAreRejected() throws Exception {
        fresh(NOW); presence.login(first,"alice",()->true);
        var admitted=new CountDownLatch(1); var release=new CountDownLatch(1); var completed=new AtomicBoolean();
        try(var worker=Executors.newSingleThreadExecutor()) {
            var old=worker.submit(()->{ if(presence.admit(first)){admitted.countDown(); release.await(5,TimeUnit.SECONDS); completed.set(true);} return null; });
            try { assertThat(admitted.await(2,TimeUnit.SECONDS)).isTrue(); presence.terminate(command(first),owner,clock,8); assertThat(presence.admit(first)).isFalse(); }
            finally { release.countDown(); }
            old.get(5,TimeUnit.SECONDS); assertThat(completed).isTrue();
        }
    }
    @Test void requestGateSeparatesInteractiveCookieFromBasicAndRejectsCookieAfterLocalRestart() throws Exception {
        fresh(NOW); var request=interactiveRequest(); var key=SessionKeys.read(request.getSession()::getAttribute);
        var response=new MockHttpServletResponse(); var reached=new AtomicBoolean();
        var filter=new SessionRevocationFilter(presence);
        filter.doFilter(request,response,(incoming,outgoing)->reached.set(true)); assertThat(reached).isTrue();
        presence.terminate(command(key),owner,clock,8);
        var rejected=new MockHttpServletResponse(); reached.set(false);
        filter.doFilter(request,rejected,(incoming,outgoing)->reached.set(true)); assertThat(rejected.getStatus()).isEqualTo(401); assertThat(reached).isFalse();
        var afterRestart=new MockHttpServletResponse();
        new SessionRevocationFilter(new LocalPresenceRegistry()).doFilter(request,afterRestart,(incoming,outgoing)->reached.set(true));
        assertThat(afterRestart.getStatus()).isEqualTo(401);
        // A Basic request carries independently authenticated credentials even if it has the same UI cookie.
        var basicContext=SecurityContextHolder.createEmptyContext();
        basicContext.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice",null,List.of()));
        SecurityContextHolder.setContext(basicContext);
        var basic=new MockHttpServletResponse(); filter.doFilter(request,basic,(incoming,outgoing)->reached.set(true));
        assertThat(reached).isTrue(); assertThat(basic.getStatus()).isEqualTo(200);
    }
    private MockHttpServletRequest interactiveRequest() {
        var context=SecurityContextHolder.createEmptyContext(); context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice",null,List.of()));
        SecurityContextHolder.setContext(context); var request=new MockHttpServletRequest(); var session=request.getSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,context);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        SessionKeys.startInteractiveLogin((name,value)->{session.setAttribute(name,value);new HttpSessionPresenceListener(presence).attributeAdded(new jakarta.servlet.http.HttpSessionBindingEvent(session,name,value));});
        return request;
    }

    @Test void asynchronousAdmittedRequestDrainsOnlyAtCompletion() throws Exception {
        fresh(NOW); var request = interactiveRequest(); request.setAsyncSupported(true);
        var key = SessionKeys.read(request.getSession()::getAttribute); var target = new Target(owner, key, "alice");
        new SessionRevocationFilter(presence).doFilter(request, new MockHttpServletResponse(), (incoming, outgoing) -> request.startAsync());
        presence.terminate(command(key), owner, clock, 8);
        assertThat(presence.readyToClose(target)).isFalse();
        request.getAsyncContext().complete(); assertThat(presence.readyToClose(target)).isTrue();
    }

    @Test void invalidationBetweenSecurityAuthenticationAndAdmissionCannotHideTheRevokedKey() throws Exception {
        fresh(NOW); var request = interactiveRequest(); var key = SessionKeys.read(request.getSession()::getAttribute);
        var response = new MockHttpServletResponse(); var reached = new AtomicBoolean();
        SessionRevocationFilter.identityCapture().doFilter(request, response, (incoming, outgoing) -> {
            presence.terminate(command(key), owner, clock, 8); request.getSession().invalidate();
            new SessionRevocationFilter(presence).doFilter(request, response, (next, result) -> reached.set(true));
        });
        assertThat(response.getStatus()).isEqualTo(401); assertThat(reached).isFalse();
    }
}
