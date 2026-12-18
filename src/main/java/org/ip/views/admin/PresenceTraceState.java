package org.ip.views.admin;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.TraceService;

/** Registry/settings only; saved evidence is queried separately for the selected card. */
record PresenceTraceState(TraceService.Window requested, UUID lookupWindow, String status, String source) {
    static PresenceTraceState disabled() { return new PresenceTraceState(null,null,"Не подключено",""); }
    static PresenceTraceState resolve(RegistryReader.Session session, RegistryReader.Instance owner, Instant now,
                                      Duration staleAfter, Map<String,TraceService.Window> windows, boolean available) {
        if (!available) return new PresenceTraceState(null,null,"Настройки TRACE недоступны","");
        TraceService.Window wanted = null;
        if ("ACTIVE".equals(session.state()) && "UP".equals(owner.state())) {
            wanted = windows.get("SESSION:" + session.sessionKey());
            if (wanted != null && (!session.runId().equals(wanted.scope().runId()) || !session.userId().equals(wanted.scope().userId()))) wanted = null;
            if (wanted == null) wanted = windows.get("USER:" + session.userId());
            if (wanted == null) wanted = windows.get("ALL");
            if (wanted != null && !wanted.traceUntil().isAfter(now)) wanted = null;
        }
        if (wanted == null) return new PresenceTraceState(null, session.appliedTraceWindowId(),
                session.appliedTraceWindowId() == null ? "Нет действующего запроса" : "Нет запроса · последнее применённое окно",
                session.appliedTraceWindowId() == null ? "" : "Последнее подтверждение");
        String source = switch(wanted.scope().type()) { case SESSION -> "Сеанс"; case USER -> "Пользователь"; case ALL -> "Все пользователи"; };
        var sessionAge = PresenceDetails.ageMillis(session.publishedAt(), now);
        var ownerAge = PresenceDetails.ageMillis(owner.heartbeatAt(), now);
        boolean fresh = sessionAge != null && sessionAge <= staleAfter.toMillis() && ownerAge != null && ownerAge <= staleAfter.toMillis();
        boolean exact = wanted.windowId().equals(session.appliedTraceWindowId()) && wanted.traceUntil().equals(session.appliedTraceUntil());
        String status = !owner.capabilities().contains("SESSION_TRACE") ? "Нет покрытия подтверждения"
                : !fresh ? "Запрошено · сведения устарели" : exact ? "Применено" : "Запрошено · ожидается подтверждение";
        return new PresenceTraceState(wanted, wanted.windowId(), status, source);
    }
}
