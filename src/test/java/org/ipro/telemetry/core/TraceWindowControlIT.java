package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.util.UUID;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.TraceService.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.security.access.AccessDeniedException;

class TraceWindowControlIT {
    @Test void h2StopsExactStaleSessionWindow() throws Exception { staleStop(false); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlStopsExactStaleSessionWindow() throws Exception { staleStop(true); }

    private void staleStop(boolean postgres) throws Exception {
        try (var db = AddressedTraceWindowsIT.fixture(postgres)) {
            db.jdbc.update("UPDATE diag_session SET published_at=CURRENT_TIMESTAMP");
            var scope = Scope.session(db.run, db.first, "alice");
            var user = db.trace.changeWindow(Scope.user("alice"), null, 5, "Широкая область");
            var first = db.trace.changeWindow(scope, null, 5, "Первое окно");
            var next = db.trace.changeWindow(scope, first.window().windowId(), 5, "Новое поколение");
            db.jdbc.update("UPDATE diag_session SET published_at=CURRENT_TIMESTAMP - INTERVAL '2' MINUTE");
            db.jdbc.update("UPDATE diag_instance SET heartbeat_at=CURRENT_TIMESTAMP - INTERVAL '2' MINUTE");
            assertThatThrownBy(() -> db.trace.changeWindow(scope, next.window().windowId(), 5, "Продление"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> db.trace.startWindow(Scope.session(db.run, db.second, "alice"), 5))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> db.trace.replaceWindow(scope, next.window().windowId(), 5))
                    .isInstanceOf(IllegalArgumentException.class);
            db.trace.setTargetStaleAfter(java.time.Duration.ofMinutes(3));
            var otherScope = Scope.session(db.run, db.second, "alice");
            var extended = db.trace.startWindow(otherScope, 5);
            db.trace.stopWindow(otherScope, extended.windowId());
            db.trace.setTargetStaleAfter(java.time.Duration.ofSeconds(60));
            assertThatThrownBy(() -> db.trace.changeWindow(scope, first.window().windowId(), null, "Старая карточка"))
                    .isInstanceOf(TraceService.WindowConflictException.class);
            assertThatThrownBy(() -> db.trace.changeWindow(Scope.session(db.run, db.first, "other"), next.window().windowId(), null, "Чужой пользователь"))
                    .isInstanceOf(TraceService.WindowConflictException.class);
            var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
            var auth = context.getAuthentication(); context.setAuthentication(null);
            assertThatThrownBy(() -> db.trace.changeWindow(scope, next.window().windowId(), null, "Без прав"))
                    .isInstanceOf(AccessDeniedException.class);
            context.setAuthentication(auth);
            assertThat(db.trace.changeWindow(scope, next.window().windowId(), null, "Остановить спящую JVM").auditConfirmed()).isTrue();
            assertThat(db.trace.effectiveWindow("alice", db.run, db.first).windowId()).isEqualTo(user.window().windowId());
        }
    }
    @Test void h2AuditedControlsAndLimits() throws Exception { controls(false); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlAuditedControlsAndLimits() throws Exception { controls(true); }
    @Test void h2AuditFailureBeforeAndAfterEffect() throws Exception { failures(false); }
    @Test @EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
    void postgresqlAuditFailureBeforeAndAfterEffect() throws Exception { failures(true); }

    private void controls(boolean postgres) throws Exception {
        try (var db=AddressedTraceWindowsIT.fixture(postgres)) {
            db.jdbc.update("UPDATE diag_session SET published_at=CURRENT_TIMESTAMP");
            var scope=Scope.session(db.run,db.first,"alice");
            var opened=db.trace.changeWindow(scope,null,1,"Проверка выбранного входа");
            assertThat(opened.auditConfirmed()).isTrue();
            var events=db.jdbc.queryForList("SELECT operation,user_id,session_id,trace_window_id,payload FROM operation_log WHERE event_type='SECURITY' ORDER BY id");
            assertThat(events).hasSize(2);
            assertThat(events.getFirst().get("operation")).isEqualTo("TraceControl.REQUESTED");
            assertThat(events).allSatisfy(event -> assertThat(event.get("user_id")).isEqualTo("operator"));
            assertThat(events.getFirst().get("trace_window_id")).isEqualTo(opened.window().windowId());
            assertThat(events.getLast().get("trace_window_id")).isEqualTo(opened.window().windowId());
            assertThat(events.getLast().get("session_id")).isEqualTo(db.first.toString());
            assertThat(events.getLast().get("payload").toString()).contains(opened.requestId().toString(),"Проверка выбранного входа",db.run.toString(),"databaseTime","alice");
            var replacement=db.trace.changeWindow(scope,opened.window().windowId(),2,"Продолжить проверку");
            assertThatThrownBy(() -> db.trace.changeWindow(scope,opened.window().windowId(),null,"Устаревший stop"))
                    .isInstanceOf(TraceService.WindowConflictException.class);
            assertThat(db.trace.effectiveWindow("alice",db.run,db.first).windowId()).isEqualTo(replacement.window().windowId());
            var user=db.trace.changeWindow(Scope.user("alice"),null,5,"Все входы логина");
            assertThat(db.trace.changeWindow(scope,replacement.window().windowId(),null,"Завершить сеансовый сбор").auditConfirmed()).isTrue();
            assertThat(db.trace.effectiveWindow("alice",db.run,db.first)).isEqualTo(user.window());
            // Expired rows can be opened again without overwriting an active concurrent generation.
            db.jdbc.update("UPDATE trace_settings SET trace_until=CURRENT_TIMESTAMP - INTERVAL '1' MINUTE WHERE scope_key=?",scope.key());
            var expired=db.trace.startWindow(scope,1);
            db.jdbc.update("UPDATE trace_settings SET trace_until=CURRENT_TIMESTAMP - INTERVAL '1' MINUTE WHERE scope_key=?",scope.key());
            var fresh=db.trace.changeWindow(scope,null,1,"Повтор после истечения");
            assertThat(fresh.window().windowId()).isNotEqualTo(expired.windowId());
            assertThatThrownBy(() -> db.trace.changeWindow(scope,null,1,"Конкурентное включение")).isInstanceOf(TraceService.WindowConflictException.class);
            for (Integer invalid : java.util.List.of(0,61)) assertThatThrownBy(() -> db.trace.changeWindow(scope,null,invalid,"test")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> db.trace.changeWindow(scope,null,1," ")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> db.trace.changeWindow(scope,null,1,"x".repeat(501))).isInstanceOf(IllegalArgumentException.class);
            db.jdbc.update("UPDATE diag_session SET published_at=CURRENT_TIMESTAMP - INTERVAL '2' MINUTE WHERE session_key=?",db.first);
            assertThatThrownBy(() -> db.trace.changeWindow(scope,fresh.window().windowId(),1,"Старый адресат")).isInstanceOf(IllegalArgumentException.class);
            db.jdbc.update("UPDATE diag_session SET published_at=CURRENT_TIMESTAMP");
            db.jdbc.update("UPDATE diag_instance SET capabilities=''");
            assertThatThrownBy(() -> db.trace.changeWindow(scope,fresh.window().windowId(),1,"Нет покрытия")).isInstanceOf(IllegalArgumentException.class);
            db.jdbc.update("UPDATE diag_instance SET capabilities='SESSION_TRACE'");
            db.jdbc.update("UPDATE diag_session SET state='ENDED' WHERE session_key=?",db.first);
            assertThatThrownBy(() -> db.trace.changeWindow(scope,fresh.window().windowId(),1,"Завершённый вход")).isInstanceOf(IllegalArgumentException.class);
            var noop=org.mockito.Mockito.mock(org.ipro.telemetry.api.EventSink.class);
            org.mockito.Mockito.when(noop.isNoop()).thenReturn(true);
            var unavailable=new TraceServiceImpl(db.jdbc,() -> noop,true,db.clock,true,true,db.presence);
            assertThatThrownBy(() -> unavailable.changeWindow(Scope.all(),null,1,"Нет приёмника"))
                    .isInstanceOf(TraceService.StartUnavailableException.class);
            var disabled=new TraceServiceImpl(db.jdbc,() -> db.sink,false,db.clock,true,true,db.presence);
            assertThatThrownBy(() -> disabled.changeWindow(Scope.all(),null,1,"Журнал выключен"))
                    .isInstanceOf(TraceService.StartUnavailableException.class);
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated("alice",null,java.util.List.of()));
            assertThatThrownBy(() -> db.trace.changeWindow(Scope.all(),null,1,"Общий сбор")).isInstanceOf(AccessDeniedException.class);
        }
    }
    private void failures(boolean postgres) throws Exception {
        try (var db=AddressedTraceWindowsIT.fixture(postgres)) {
            var scope=Scope.user("alice");
            db.jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT reject_request CHECK (operation <> 'TraceControl.REQUESTED')");
            assertThatThrownBy(() -> db.trace.changeWindow(scope,null,1,"Причина")).isInstanceOf(TraceService.AuditUnavailableException.class);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings",Integer.class)).isZero();
            assertThat(db.sink.getState().failedBatches()).isEqualTo(1);
            db.jdbc.execute("ALTER TABLE operation_log DROP CONSTRAINT reject_request");
            db.jdbc.execute("ALTER TABLE operation_log ADD CONSTRAINT reject_result CHECK (operation <> 'TraceControl.STARTED')");
            var result=db.trace.changeWindow(scope,null,1,"Сбой результата");
            assertThat(result.auditConfirmed()).isFalse();
            assertThat(db.trace.effectiveWindow("alice",db.run,db.first)).isEqualTo(result.window());
            assertThat(db.sink.getState().failedBatches()).isEqualTo(2);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM operation_log WHERE operation='TraceControl.REQUESTED'",Integer.class)).isEqualTo(1);
            db.sink.close();
            var stopped=db.trace.changeWindow(scope,result.window().windowId(),null,"Остановить даже при закрытом приёмнике");
            assertThat(stopped.auditConfirmed()).isFalse();
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM trace_settings",Integer.class)).isZero();
            assertThat(db.sink.acceptDurableConfirmed(new org.ipro.telemetry.api.TelemetryEvent(org.ipro.telemetry.api.EventType.SECURITY,
                    "INFO",java.time.Instant.now(),null,null,"operator",null,"closed",null,null,null,null,false,null,null))).isFalse();
        }
    }
}
