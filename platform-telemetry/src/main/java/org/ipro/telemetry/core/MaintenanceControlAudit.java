package org.ipro.telemetry.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.MaintenancePolicy;
import org.ipro.telemetry.api.TelemetryEvent;

/** Only visible if the policy and this event commit together. Never labels an uncommitted attempt CHANGED. */
final class MaintenanceControlAudit {
    private static final ObjectMapper JSON = new ObjectMapper();
    private MaintenanceControlAudit() { }

    static TelemetryEvent changed(UUID requestId, UUID actorSession, MaintenancePolicy before, MaintenancePolicy after) {
        var data = new LinkedHashMap<String, Object>();
        data.put("requestId", requestId.toString());
        data.put("actor", after.changedBy());
        data.put("actorSessionKey", actorSession == null ? null : actorSession.toString());
        data.put("expectedVersion", before.version());
        data.put("previousMode", before.mode().name());
        data.put("mode", after.mode().name());
        data.put("version", after.version());
        data.put("reason", after.reason());
        data.put("outcome", "CHANGED");
        data.put("databaseTime", after.changedAt().toString());
        var context = SqlTimingBridge.operationContext();
        var origin = context == null ? Operation.defaultOrigin() : context.origin();
        data.put("instanceId", origin.instanceId());
        data.put("runId", origin.runId());
        data.put("build", origin.build());
        data.put("occurredAt", after.changedAt().toString());
        try {
            return new TelemetryEvent(EventType.SECURITY, "INFO", after.changedAt(), null, requestId.toString(),
                    after.changedBy(), null, "MaintenancePolicy.CHANGED", "MAINTENANCE", "1", null, null,
                    false, null, JSON.writeValueAsString(data), actorSession);
        } catch (JsonProcessingException failure) { throw new IllegalStateException("Cannot encode maintenance audit", failure); }
    }
}
