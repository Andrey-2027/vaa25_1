package org.ipro.telemetry.api;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Bounded, detached snapshot used by operation and UI error events. */
public record ErrorDetails(List<Cause> causes, String rootCauseType, String diagnosticCode, String codeSource,
                           Location location, boolean causesTruncated, boolean causeCycle,
                           boolean stackTruncated, boolean textTruncated) {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_CAUSE_DEPTH = 32;
    private static final int MAX_SAVED_CAUSES = 6;
    private static final int MAX_STACK_FRAMES = 6;
    private static final int MAX_LOCATION_FRAMES = 128;
    private static final int MAX_PAYLOAD_BYTES = 20_000;
    static final int MAX_CAUSE_MESSAGE = 320;
    static final int MAX_TYPE_LENGTH = 128;
    static final int MAX_CODE_LENGTH = 64;
    private static final List<String> INFRASTRUCTURE_PACKAGES = List.of(
            "java.", "jdk.", "sun.", "javax.", "jakarta.", "org.springframework.", "org.hibernate.",
            "com.vaadin.", "org.apache.", "org.aspectj.", "org.postgresql.", "org.h2.", "com.zaxxer.",
            "com.fasterxml.", "org.ipro.telemetry.", "org.ipro.vaadin.telemetry.");

    public ErrorDetails {
        causes = List.copyOf(causes);
    }

    public record Cause(String type, String message, List<String> stack) {
        public Cause {
            stack = List.copyOf(stack);
        }
    }

    public record Location(String className, String methodName) { }

    public static ErrorDetails capture(Throwable failure) {
        CauseChain scanned = scan(failure);
        List<Throwable> chain = scanned.exceptions();
        Throwable root = !scanned.cycle() && !scanned.truncated() ? chain.getLast() : null;
        List<Throwable> retained = new ArrayList<>(chain.subList(0, Math.min(chain.size(), MAX_SAVED_CAUSES)));
        if (root != null && chain.size() > MAX_SAVED_CAUSES) {
            retained.set(retained.size() - 1, root);
        }
        boolean causesTruncated = scanned.truncated() || chain.size() > retained.size();
        var text = new TextLimit();
        List<Cause> causes = new ArrayList<>(retained.size());
        boolean stackTruncated = false;
        Location location = null;
        Location platformLocation = null;
        String code = null;
        for (Throwable item : chain.reversed()) {
            if (code == null && item instanceof SQLException sql && sql.getSQLState() != null
                    && !sql.getSQLState().isBlank()) {
                code = text.limit(sql.getSQLState(), MAX_CODE_LENGTH);
            }
            if (location != null) {
                continue;
            }
            StackTraceElement[] stack = item.getStackTrace();
            for (int index = 0; index < Math.min(stack.length, MAX_LOCATION_FRAMES); index++) {
                StackTraceElement frame = stack[index];
                String className = frame.getClassName();
                if (className.contains("$$") || INFRASTRUCTURE_PACKAGES.stream().anyMatch(className::startsWith)) {
                    continue;
                }
                if (!className.startsWith("org.ipro.")) {
                    location = new Location(text.limit(className, MAX_TYPE_LENGTH), text.limit(frame.getMethodName(), MAX_TYPE_LENGTH));
                    break;
                }
                if (platformLocation == null) {
                    platformLocation = new Location(text.limit(className, MAX_TYPE_LENGTH), text.limit(frame.getMethodName(), MAX_TYPE_LENGTH));
                }
            }
        }
        for (Throwable item : retained) {
            StackTraceElement[] frames = item.getStackTrace();
            List<String> stack = new ArrayList<>();
            for (int index = 0; index < Math.min(frames.length, MAX_STACK_FRAMES); index++) {
                stack.add(text.limit(frames[index].toString(), 160));
            }
            stackTruncated |= frames.length > stack.size();
            causes.add(new Cause(text.limit(item.getClass().getName(), MAX_TYPE_LENGTH),
                    text.limit(item.getMessage(), MAX_CAUSE_MESSAGE), stack));
        }
        String rootType = root == null ? null : text.limit(root.getClass().getName(), MAX_TYPE_LENGTH);
        return new ErrorDetails(causes, rootType, code, code == null ? null : "SQLSTATE",
                location == null ? platformLocation : location, causesTruncated, scanned.cycle(), stackTruncated, text.truncated);
    }

    static CauseChain scan(Throwable failure) {
        Objects.requireNonNull(failure, "failure");
        List<Throwable> chain = new ArrayList<>();
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable current = failure;
        while (current != null && chain.size() < MAX_CAUSE_DEPTH && visited.add(current)) {
            chain.add(current);
            try {
                current = current.getCause();
            } catch (RuntimeException ignored) {
                return new CauseChain(chain, false, true);
            }
        }
        boolean cycle = current != null && visited.contains(current);
        return new CauseChain(chain, cycle, current != null && !cycle);
    }

    record CauseChain(List<Throwable> exceptions, boolean cycle, boolean truncated) { }

    public String summary() {
        Cause first = causes.getFirst();
        return first.message() == null ? first.type() : first.type() + ": " + first.message();
    }

    public String standalonePayload() {
        return standalonePayload(null);
    }

    public String standalonePayload(ErrorOccurrences.Reference reference) {
        return standalonePayload(reference, null);
    }

    public String standalonePayload(ErrorOccurrences.Reference reference, java.util.UUID sessionKey) {
        return standalonePayload(reference, null, sessionKey);
    }

    public String technicalPayload(ErrorOccurrences.Reference reference) {
        return technicalPayload(reference, null);
    }

    public String technicalPayload(ErrorOccurrences.Reference reference, java.util.UUID sessionKey) {
        return standalonePayload(reference, ErrorFingerprint.forOccurrence(this, reference), sessionKey);
    }

    private String standalonePayload(ErrorOccurrences.Reference reference, ErrorFingerprint fingerprint,
                                     java.util.UUID sessionKey) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (reference != null) {
            payload.put("occurrenceId", reference.occurrenceId());
            payload.put("operationId", reference.operationId());
            payload.put("traceId", reference.traceId());
            payload.put("occurredAt", reference.occurredAt().toString());
            if(reference.origin()!=null) {
                payload.put("instanceId",reference.origin().instanceId());
                payload.put("runId",reference.origin().runId());
                payload.put("build",reference.origin().build());
            }
        }
        if (sessionKey != null) payload.put("sessionKey", sessionKey);
        if (fingerprint != null) payload.put("errorFingerprint", fingerprint);
        payload.put("errorDetails", this);
        try {
            String json = MAPPER.writeValueAsString(payload);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_PAYLOAD_BYTES) {
                return json;
            }
            payload.put("errorDetails", withoutStack());
            json = MAPPER.writeValueAsString(payload);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_PAYLOAD_BYTES) {
                return json;
            }
        } catch (JsonProcessingException e) {
            // The small reference can still be written without the description.
        }
        payload.remove("errorDetails");
        payload.put("errorDetailsOmitted", true);
        try {
            String json = MAPPER.writeValueAsString(payload);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_PAYLOAD_BYTES) {
                return json;
            }
        } catch (JsonProcessingException ignored) {
        }
        return "{\"errorDetailsOmitted\":true}";
    }

    public ErrorDetails withoutStack() {
        if (causes.stream().allMatch(item -> item.stack().isEmpty())) {
            return this;
        }
        List<Cause> compact = causes.stream().map(item -> new Cause(item.type(), item.message(), List.of())).toList();
        return new ErrorDetails(compact, rootCauseType, diagnosticCode, codeSource, location,
                causesTruncated, causeCycle, true, textTruncated);
    }

    private static final class TextLimit {
        private boolean truncated;

        private String limit(String value, int maxLength) {
            if (value == null || value.length() <= maxLength) {
                return value;
            }
            truncated = true;
            int end = Character.isHighSurrogate(value.charAt(maxLength - 1)) ? maxLength - 1 : maxLength;
            return value.substring(0, end);
        }
    }
}
