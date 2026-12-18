package org.ipro.telemetry.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.SessionTerminationService.Command;
import org.ipro.telemetry.api.TelemetryEvent;

/** All actor and target data come from the captured command, including on an unauthenticated owner worker. */
final class SessionControlAudit {
    private static final ObjectMapper JSON = new ObjectMapper();
    private SessionControlAudit() { }

    static boolean write(EventSink sink, Command command, String phase, Instant time, String rejection) {
        var target = command.target(); var data = new LinkedHashMap<String, Object>();
        data.put("commandId", command.commandId().toString()); data.put("commandType", "TERMINATE_SESSION");
        data.put("protocolVersion", command.protocolVersion()); data.put("phase", phase);
        data.put("actor", command.requestedBy()); data.put("actorSessionKey", command.requestedBySessionKey());
        data.put("targetRunId", target.runId().toString()); data.put("targetSessionKey", target.sessionKey().toString());
        data.put("targetUser", target.userId()); data.put("reason", command.reason());
        data.put("createdAt", command.createdAt().toString()); data.put("expiresAt", command.expiresAt().toString());
        data.put("databaseTime", time.toString()); data.put("state", command.state().name());
        data.put("outcome", "RESULT".equals(phase) ? command.state().name() : phase);
        var context = SqlTimingBridge.operationContext();
        var writer = context == null ? Operation.defaultOrigin() : context.origin();
        data.put("instanceId", writer.instanceId()); data.put("runId", writer.runId()); data.put("build", writer.build());
        data.put("occurredAt", time.toString());
        data.put("resultCode", command.resultCode()); data.put("rejection", rejection);
        data.put("completedAt", command.completedAt() == null ? null : command.completedAt().toString());
        data.put("appliedAt", command.appliedAt() == null ? null : command.appliedAt().toString());
        // DONE confirms local revocation/absence. Physical HTTP/Vaadin completion remains a separate lifecycle.
        data.put("confirmsPhysicalClosure", false);
        try {
            return sink != null && !sink.isNoop() && sink.acceptDurableConfirmed(new TelemetryEvent(
                    EventType.SECURITY, "REJECTED".equals(phase) || "FAILED".equals(command.state().name()) ? "WARN" : "INFO",
                    time, null, command.commandId().toString(), command.requestedBy(), null,
                    "SessionTermination." + phase, "SESSION", target.sessionKey().toString(),
                    null, null, false, null, JSON.writeValueAsString(data), target.sessionKey()));
        } catch (Exception failure) { return false; }
    }
}
