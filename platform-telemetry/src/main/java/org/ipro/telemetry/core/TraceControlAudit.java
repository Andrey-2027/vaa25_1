package org.ipro.telemetry.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.TelemetryEvent;
import org.ipro.telemetry.api.TraceService.Scope;
import org.ipro.telemetry.api.TraceService.Window;

/** Request and result share a captured actor/request ID; sink failures never imply a successful audit. */
final class TraceControlAudit {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final UUID requestId = UUID.randomUUID();
    private final String actor, reason;
    private final Scope scope;
    private final UUID expected, actorSession = SessionKeys.current();
    private final Integer minutes;
    private final UUID windowId;
    TraceControlAudit(String actor, Scope scope, UUID expected, Integer minutes, String reason) {
        this.actor=actor; this.scope=scope; this.expected=expected; this.minutes=minutes; this.reason=reason;
        windowId=minutes == null ? expected : UUID.randomUUID();
    }
    UUID requestId() { return requestId; }
    UUID windowId() { return windowId; }
    boolean write(EventSink sink, Instant time, String outcome, Window window) {
        var data = new LinkedHashMap<String,Object>();
        data.put("requestId",requestId.toString()); data.put("actor",actor);
        data.put("actorSessionKey",actorSession == null ? null : actorSession.toString());
        data.put("reason",reason); data.put("scope",scope.type().name()); data.put("scopeKey",scope.key());
        data.put("targetUser",scope.userId()); data.put("targetRunId",scope.runId() == null ? null : scope.runId().toString());
        data.put("targetSessionKey",scope.sessionKey() == null ? null : scope.sessionKey().toString());
        data.put("expectedWindowId",expected == null ? null : expected.toString()); data.put("minutes",minutes);
        UUID id = window == null ? windowId : window.windowId();
        data.put("windowId",id == null ? null : id.toString());
        data.put("traceUntil",window == null ? null : window.traceUntil().toString());
        data.put("databaseTime",time.toString()); data.put("outcome",outcome);
        try {
            return sink != null && !sink.isNoop() && sink.acceptDurableConfirmed(new TelemetryEvent(
                    EventType.SECURITY,"REJECTED".equals(outcome) ? "WARN" : "INFO",time,null,requestId.toString(),actor,null,
                    "TraceControl."+outcome,"TRACE",scope.key(),null,null,false,null,JSON.writeValueAsString(data),
                    scope.sessionKey(),id,window == null ? null : window.traceUntil()));
        } catch (RuntimeException | JsonProcessingException failure) { return false; }
    }
}
