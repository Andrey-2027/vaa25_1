package org.ipro.telemetry.api;

import java.sql.SQLException;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ErrorFingerprintTest {
    @Test void occurrenceRetainsOriginAfterScopeClosureAndPayloadRoundTrip() {
        var origin=new OperationDetails.Origin("instance-A","run-A","build-A");
        var failure=new IllegalStateException("unexpected");
        try(var request=ErrorOccurrences.openRequest("request")) {
            var early=ErrorOccurrences.identify(failure,null);
            try(var operation=ErrorOccurrences.openOperation("operation","trace",origin)) {
                assertThat(ErrorOccurrences.identify(failure,null).occurrenceId()).isEqualTo(early.occurrenceId());
            }
            var reference=ErrorOccurrences.identify(failure,null);
            assertThat(reference.origin()).isEqualTo(origin);
            assertThat(OperationDetailsReader.readOccurrence(ErrorDetails.capture(failure).technicalPayload(reference)))
                    .isEqualTo(reference);
        }
        var legacy=new ErrorOccurrences.Reference("case","operation","trace",java.time.Instant.now());
        assertThat(legacy.origin()).isNull();
    }

    @Test
    void differentIdsLinesAndDeliveryWrappersShareTheFingerprint() {
        var first = failure("Document id=12 ownerId='S-44' request 77ec20da-281f-41e1-9270-2e938b79c62a",
                "23505", "save", 10);
        var retry = failure("Document id=53 ownerId='S-27' request 7ce5fca5-1fe8-481c-851d-84b2ffb3233b",
                "23505", "save", 60);
        assertThat(key(new IllegalStateException("ACTION wrapper", first), "case-1"))
                .isEqualTo(key(new RuntimeException("UI wrapper", retry), "case-2"));
        assertThat(key(first, "case-1").version()).isEqualTo(2);
        assertThat(key(first, "case-1").limited()).isFalse();
    }

    @Test
    void preservesRootTypeLocationSqlStateAndDatabaseNames() {
        var first = key(failure("duplicate key violates constraint \"uk_items_2\"", "23505", "save", 10), "case-1");
        assertThat(first).isNotEqualTo(key(failure("duplicate key violates constraint \"uk_items_3\"", "23505", "save", 10), "case-2"));
        assertThat(first).isNotEqualTo(key(failure("duplicate key violates constraint \"uk_items_2\"", "23503", "save", 10), "case-2"));
        assertThat(first).isNotEqualTo(key(failure("duplicate key violates constraint \"uk_items_2\"", "23505", "rename", 10), "case-2"));
        var other = new IllegalStateException("duplicate key violates constraint \"uk_items_2\"");
        other.setStackTrace(failure("unused", "23505", "save", 10).getStackTrace());
        assertThat(first).isNotEqualTo(key(other, "case-2"));
        assertThat(key(failure("constraint \"id=1\"", "23505", "save", 10), "case-1"))
                .isNotEqualTo(key(failure("constraint \"id=2\"", "23505", "save", 10), "case-2"));
        assertThat(key(failure("driver error #12", "23505", "save", 10), "case-1"))
                .isNotEqualTo(key(failure("driver error #13", "23505", "save", 10), "case-2"));
    }

    @Test
    void normalizesDriverValuesAndRetainsEntityAndConstraintNames() {
        String prefix = "duplicate key violates unique constraint \"uk_document\"\n  Detail: Key (id)=(%s) already exists.";
        assertThat(key(failure(prefix.formatted("A'1"), "23505", "save", 10), "first"))
                .isEqualTo(key(failure(prefix.formatted("B'4"), "23505", "save", 10), "second"));
        String entity = "Object [example.%s#%s] was modified";
        var saved = key(failure(entity.formatted("Document", "12"), "23505", "save", 10), "first");
        assertThat(saved).isEqualTo(key(failure(entity.formatted("Document", "75"), "23505", "save", 10), "second"));
        assertThat(saved).isNotEqualTo(key(failure(entity.formatted("Item", "75"), "23505", "save", 10), "second"));
    }

    @Test
    void incompleteEvidenceUsesOnlyTheKnownOccurrenceAndDoesNotInventHistoricalLinks() {
        var error = new IllegalStateException("failure");
        error.setStackTrace(new StackTraceElement[0]);
        assertThat(key(error, "one").limited()).isTrue();
        assertThat(key(error, "one")).isEqualTo(ErrorFingerprint.from(null, "one"));
        assertThat(key(error, "one")).isNotEqualTo(key(error, "two"));
        assertThat(key(error, null)).isNull();
        assertThat(key(failure("x".repeat(400), "23505", "save", 10), "three").limited()).isTrue();
    }

    @Test
    void witnessesInOneScopeKeepTheFirstFingerprintEvenIfDetailsAreMissing() {
        var failure = failure("id=123", "23505", "save", 10);
        try (var request = ErrorOccurrences.openRequest("trace")) {
            var occurrence = ErrorOccurrences.identify(failure, null);
            var original = ErrorFingerprint.forOccurrence(ErrorDetails.capture(failure), occurrence);
            assertThat(ErrorFingerprint.forOccurrence(null, occurrence)).isEqualTo(original);
        }
    }

    private static ErrorFingerprint key(Throwable failure, String occurrenceId) {
        return ErrorFingerprint.from(ErrorDetails.capture(failure), occurrenceId);
    }

    private static SQLException failure(String message, String state, String method, int line) {
        var error = new SQLException(message, state);
        error.setStackTrace(new StackTraceElement[]{new StackTraceElement("example.DocumentService", method, "DocumentService.java", line)});
        return error;
    }
}
