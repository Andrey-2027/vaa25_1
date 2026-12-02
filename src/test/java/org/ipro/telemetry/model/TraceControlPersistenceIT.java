package org.ipro.telemetry.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.core.NoopEventSink;
import org.ipro.telemetry.core.TraceServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class TraceControlPersistenceIT {
    @Test void h2ControlAuthorizationAndDeadlines(){verify("jdbc:h2:mem:trace_control_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");}
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlControlAuthorizationAndDeadlines(){verify(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));}
    private static void verify(String url,String user,String password) {
        var previous=SecurityContextHolder.getContext();var source=new DriverManagerDataSource(url,user,password);
        var admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));String schema="trace_control_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE SCHEMA \""+schema+"\"");source.setSchema(schema);var jdbc=new JdbcTemplate(source);
        try {
            jdbc.execute("CREATE TABLE trace_settings(user_id varchar(255) PRIMARY KEY, trace_until timestamp with time zone, created_at timestamp with time zone, created_by varchar(255))");
            var sink=new AtomicReference<EventSink>(mock(EventSink.class));var trace=new TraceServiceImpl(jdbc,sink::get,true);
            SecurityContextHolder.clearContext();assertThatThrownBy(()->trace.startTrace("system",5)).isInstanceOf(AccessDeniedException.class);
            var journal=new org.ipro.telemetry.core.JournalQueryService(jdbc);
            assertThatThrownBy(()->journal.exportTrace(9,true)).isInstanceOf(AccessDeniedException.class);
            var anon=new AnonymousAuthenticationToken("key","anonymousUser",List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
            SecurityContextHolder.getContext().setAuthentication(anon);
            assertThatThrownBy(trace::stopAllTraces).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->journal.exportTrace(9,true)).isInstanceOf(AccessDeniedException.class);
            authenticate("alice",false);Instant before=Instant.now();trace.startTrace("alice",2);Instant after=Instant.now();
            var own=trace.activeTraces().getFirst();
            assertThat(own.traceUntil()).isBetween(before.plusSeconds(119),after.plusSeconds(121));
            assertThat(jdbc.queryForObject("SELECT created_by FROM trace_settings WHERE user_id='alice'",String.class)).isEqualTo("alice");
            for(Runnable forbidden:List.<Runnable>of(()->trace.startTrace("bob",5),()->trace.startTrace("*",5),()->trace.startTraceForAll(5),
                    ()->trace.stopTrace("bob"),()->trace.stopTrace("*"),trace::stopAllTraces))
                assertThatThrownBy(forbidden::run).isInstanceOf(AccessDeniedException.class);
            assertThat(trace.activeTraces()).containsExactly(own);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM trace_settings",Integer.class)).isEqualTo(1);
            authenticate("operator",true);trace.startTrace("bob",5);trace.startTraceForAll(10);
            assertThat(trace.activeTraces()).extracting(TraceService.TraceWindow::userId).containsExactlyInAnyOrder("alice","bob","*");
            assertThat(trace.isTraceActive("unrelated")).isTrue();
            assertThat(jdbc.queryForObject("SELECT created_by FROM trace_settings WHERE user_id='bob'",String.class)).isEqualTo("operator");
            for(int bad:List.of(0,-1,61))assertThatThrownBy(()->trace.startTrace("bob",bad)).isInstanceOf(IllegalArgumentException.class);
            assertThat(trace.activeTraces()).contains(own);
            sink.set(NoopEventSink.INSTANCE);
            assertThatThrownBy(()->trace.startTrace("bob",2)).isInstanceOf(TraceService.StartUnavailableException.class);
            trace.stopTrace("*");assertThat(trace.isTraceActive("unrelated")).isFalse();
            authenticate("alice",false);assertThatThrownBy(()->trace.stopTrace("bob")).isInstanceOf(AccessDeniedException.class);
            trace.stopTrace("alice");assertThat(trace.isTraceActive("alice")).isFalse();
            authenticate("operator",true);trace.stopAllTraces();assertThat(trace.activeTraces()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM trace_settings",Integer.class)).isZero();
        } finally {SecurityContextHolder.setContext(previous);admin.execute("DROP SCHEMA \""+schema+"\" CASCADE");}
    }
    private static void authenticate(String user,boolean admin){var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(user,null,List.of(new SimpleGrantedAuthority(admin?"ROLE_ADMIN":"ROLE_USER"))));SecurityContextHolder.setContext(context);}
}
