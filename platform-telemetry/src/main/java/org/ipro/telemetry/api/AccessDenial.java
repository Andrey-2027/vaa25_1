package org.ipro.telemetry.api;

import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.security.access.AccessDeniedException;

/** Permission facts supplied by the enforcement layer and shared with the journal. */
public record AccessDenial(String source, String reason, String operation, String key, String action,
                           String reference, String dimension, Long dimensionValueId, String entity, String message) {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Optional structured context on a permission exception. */
    public interface Source {
        AccessDenial accessDenial();
    }

    public static AccessDeniedException find(Throwable failure) {
        if (failure == null) return null;
        for (Throwable cause : ErrorDetails.scan(failure).exceptions()) {
            if (cause instanceof AccessDeniedException denial) return denial;
        }
        return null;
    }

    public static AccessDenial capture(AccessDeniedException failure, String action, ErrorOccurrences.Reference occurrence) {
        var details = failure instanceof Source source ? source.accessDenial()
                : new AccessDenial("access", "ACCESS_DENIED", null, null, null, null, null, null, null, failure.getMessage());
        String savedAction = action != null && !action.isBlank() ? action : details.operation();
        String message = details.message();
        if (message != null && message.length() > 1024) {
            int end = Character.isHighSurrogate(message.charAt(1023)) ? 1023 : 1024;
            message = message.substring(0, end);
        }
        return new AccessDenial(details.source(), details.reason(), details.operation(), details.key(), savedAction,
                occurrence.occurrenceId(), details.dimension(), details.dimensionValueId(), details.entity(),
                message);
    }

    public static AccessDenial read(String payload) {
        if (payload == null || payload.isBlank()) return null;
        try {
            var root = MAPPER.readTree(payload);
            var node = root == null ? null : root.get("accessDenial");
            if (node == null || !node.isObject()) return null;
            var denial = MAPPER.treeToValue(node, AccessDenial.class);
            String reference = denial.reference();
            return reference != null && UUID.fromString(reference).toString().equals(reference) ? denial : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
            return null;
        }
    }
}
