package org.ipro.telemetry.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Small, bounded registry evidence; never a journal payload or an operation tree. */
public record RegistryOperations(State state, Integer schemaVersion, Boolean actionObserved, Boolean browserObserved,
                                 List<Operation> running, Completed lastCompleted, Boolean errorsLimited, boolean limited) {
    public enum State { AVAILABLE, MISSING, UNSUPPORTED, INVALID }
    public record Operation(String operationId, String label, Long durationMs) { }
    public record Completed(Operation operation, Instant completedAt) { }
    public record Closure(String state, long waitMillis, boolean delayed, String error) { }
    public RegistryOperations { running = List.copyOf(running); }
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxNestingDepth(12).maxStringLength(8192).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Optional close evidence; old snapshots remain readable. */
    public static Closure readClosure(String saved) {
        if (saved == null || saved.length() > 8192 || saved.codePointCount(0, saved.length()) > 4096) return null;
        try {
            var root = JSON.readTree(saved);
            if (root == null || root.path("schemaVersion").asInt() != 2) return null;
            var closure = root.path("closure"); var state = closure.path("state");
            var wait = closure.path("waitMillis"); var delayed = closure.path("delayed"); var error = closure.path("error");
            if (!state.isTextual() || !List.of("QUEUED", "WAITING_REQUESTS", "WAITING_LOCK", "WAITING_LIFECYCLE", "ERROR").contains(state.textValue())
                    || !wait.isIntegralNumber() || !wait.canConvertToLong() || wait.longValue() < 0 || !delayed.isBoolean()
                    || !(error.isMissingNode() || error.isNull() || error.isTextual() && error.textValue().length() <= 128)) return null;
            return new Closure(state.textValue(), wait.longValue(), delayed.booleanValue(), error.isTextual() ? error.textValue() : null);
        } catch (Exception invalid) { return null; }
    }

    public static RegistryOperations read(String saved) {
        if (saved == null || saved.isBlank()) return unavailable(State.MISSING, null);
        if (saved.length() > 8192 || saved.codePointCount(0, saved.length()) > 4096) return unavailable(State.INVALID, null);
        try {
            var root = JSON.readTree(saved);
            if (!root.isObject()) return unavailable(State.INVALID, null);
            var versionNode = root.path("schemaVersion");
            if (!versionNode.isIntegralNumber() || !versionNode.canConvertToInt()) return unavailable(State.INVALID, null);
            int version = versionNode.intValue();
            if (version != 1 && version != 2) return unavailable(State.UNSUPPORTED, version);
            var items = root.path("running");
            if (!items.isArray()) return unavailable(State.INVALID, version);
            var running = new ArrayList<Operation>();
            for (var item : items) {
                if (running.size() == 5) break;
                running.add(operation(item));
            }
            Completed completed = null;
            var last = root.path("lastCompleted");
            if (!last.isMissingNode() && !last.isNull()) {
                var time = last.path("completedAt");
                completed = new Completed(operation(last), time.isTextual() ? Instant.parse(time.textValue()) : null);
            }
            return new RegistryOperations(State.AVAILABLE, version,
                    version == 2 ? bool(root.path("observed").path("action")) : null,
                    version == 2 ? bool(root.path("observed").path("browser")) : null,
                    running, completed, bool(root.path("errorsLimited")), items.size() > 5);
        } catch (Exception invalid) { return unavailable(State.INVALID, null); }
    }
    private static Operation operation(JsonNode item) {
        if (!item.isObject()) throw new IllegalArgumentException("Invalid registry operation");
        var id = item.path("operationId"); var label = item.path("label"); var duration = item.path("durationMs");
        if (!id.isTextual() || id.textValue().isBlank() || id.textValue().length() > 128
                || !label.isTextual() || label.textValue().length() > 255) throw new IllegalArgumentException("Invalid operation identity");
        Long millis = duration.isIntegralNumber() && duration.canConvertToLong() && duration.longValue() >= 0 ? duration.longValue() : null;
        return new Operation(id.textValue(), label.textValue(), millis);
    }
    private static Boolean bool(JsonNode value) { return value.isBoolean() ? value.booleanValue() : null; }
    private static RegistryOperations unavailable(State state, Integer version) {
        return new RegistryOperations(state, version, null, null, List.of(), null, null, false);
    }
}
