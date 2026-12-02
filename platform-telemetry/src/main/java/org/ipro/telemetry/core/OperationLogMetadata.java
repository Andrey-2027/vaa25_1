package org.ipro.telemetry.core;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ipro.telemetry.api.ErrorFingerprint;

/** Indexable top-level fields of the saved event, shared by both JDBC write paths. */
record OperationLogMetadata(String operationId, String occurrenceId, Instant occurredAt,
                            String instanceId, String runId, String build, ErrorFingerprint fingerprint) {
    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(1100).build())
            .build());
    private static final OperationLogMetadata EMPTY = new OperationLogMetadata(null, null, null, null, null, null, null);

    static OperationLogMetadata read(String payload, boolean technical) {
        if (payload == null || payload.isBlank()) return EMPTY;
        try (JsonParser json = MAPPER.createParser(payload)) {
            if (json.nextToken() != JsonToken.START_OBJECT) return EMPTY;
            String operation = null, occurrence = null, instance = null, run = null, build = null;
            Instant occurredAt = null;
            ErrorFingerprint fingerprint = null;
            while (json.nextToken() == JsonToken.FIELD_NAME) {
                String field = json.currentName();
                JsonToken value = json.nextToken();
                switch (field) {
                    case "operationId" -> operation = text(json, 64);
                    case "occurrenceId" -> occurrence = text(json, 64);
                    case "occurredAt" -> occurredAt = instant(text(json, 40));
                    case "instanceId" -> instance = text(json, 256);
                    case "runId" -> run = text(json, 256);
                    case "build" -> build = text(json, 256);
                    case "errorFingerprint" -> {
                        if (technical && value == JsonToken.START_OBJECT) {
                            fingerprint = readFingerprint(json);
                            continue;
                        }
                    }
                    default -> { }
                }
                json.skipChildren();
            }
            return new OperationLogMetadata(operation, occurrence, occurredAt, instance, run, build,
                    occurrence == null || occurredAt == null ? null : fingerprint);
        } catch (IOException e) {
            return EMPTY;
        }
    }

    private static ErrorFingerprint readFingerprint(JsonParser json) throws IOException {
        JsonNode node = MAPPER.readTree(json);
        var quality = node.path("limited");
        if (!quality.isBoolean() || !node.path("version").isIntegralNumber()) return null;
        try {
            return new ErrorFingerprint(node.path("version").asInt(), node.path("value").textValue(), quality.booleanValue());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String text(JsonParser json, int limit) throws IOException {
        if (!json.hasToken(JsonToken.VALUE_STRING) || json.getTextLength() > limit) return null;
        String value = json.getText();
        return value.isBlank() ? null : value;
    }

    private static Instant instant(String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }
}
