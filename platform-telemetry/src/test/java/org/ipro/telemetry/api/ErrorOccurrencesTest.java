package org.ipro.telemetry.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ErrorOccurrencesTest {
    @Test
    void reusesAnOccurrenceAcrossWrappersAndSeparatesAttempts() {
        var failure = new IllegalStateException("same message");
        var wrapper = new IllegalArgumentException("wrapper", failure);
        try (var request = ErrorOccurrences.openRequest("request-trace")) {
            ErrorOccurrences.Reference first;
            try (var operation = ErrorOccurrences.openOperation("attempt-1", "request-trace")) {
                first = ErrorOccurrences.identify(failure, null);
                assertThat(ErrorOccurrences.identify(wrapper, null)).isEqualTo(first);
            }
            assertThat(ErrorOccurrences.identify(new RuntimeException(wrapper), null)).isEqualTo(first);

            ErrorOccurrences.Reference second;
            try (var operation = ErrorOccurrences.openOperation("attempt-2", "request-trace")) {
                second = ErrorOccurrences.identify(failure, null);
                assertThat(ErrorOccurrences.identify(new RuntimeException(failure), null)).isEqualTo(second);
            }
            assertThat(second.occurrenceId()).isNotEqualTo(first.occurrenceId());
            assertThat(second.operationId()).isEqualTo("attempt-2");
            assertThat(ErrorOccurrences.identify(failure, null)).isEqualTo(second);
            assertThat(ErrorOccurrences.identify(wrapper, null)).isEqualTo(first);
            assertThat(ErrorOccurrences.identify(failure, null)).isEqualTo(second);
        }
        assertThat(ErrorOccurrences.identify(failure, null).operationId()).isNull();
    }

    @Test
    void nestsOperationAndRequestScopesAndKeepsTheFirstObservedTime() {
        var failure = new IllegalStateException("failure");
        try (var request = ErrorOccurrences.openRequest("outer-trace")) {
            var beforeOperation = ErrorOccurrences.identify(failure, null);
            assertThat(beforeOperation.operationId()).isNull();
            try (var operation = ErrorOccurrences.openOperation("outer-operation", "outer-trace")) {
                var enriched = ErrorOccurrences.identify(new IllegalArgumentException(failure), null);
                assertThat(enriched.occurrenceId()).isEqualTo(beforeOperation.occurrenceId());
                assertThat(enriched.occurredAt()).isEqualTo(beforeOperation.occurredAt());
                assertThat(enriched.operationId()).isEqualTo("outer-operation");
                try (var nested = ErrorOccurrences.openRequest("nested-trace")) {
                    var independentRequest = ErrorOccurrences.identify(failure, null);
                    assertThat(independentRequest.traceId()).isEqualTo("nested-trace");
                    assertThat(independentRequest.operationId()).isNull();
                    assertThat(independentRequest.occurrenceId()).isNotEqualTo(enriched.occurrenceId());
                }
                assertThat(ErrorOccurrences.identify(failure, null)).isEqualTo(enriched);
            }
        }
    }

    @Test
    void keepsAlreadyKnownCausesWhenTheRequestReachesItsTrackingLimit() {
        try (var request = ErrorOccurrences.openRequest("trace")) {
            for (int index = 0; index < 255; index++) {
                ErrorOccurrences.identify(new IllegalStateException("earlier"), null);
            }
            var cause = new IllegalStateException("cause");
            var saved = ErrorOccurrences.identify(new RuntimeException(cause), null);
            assertThat(ErrorOccurrences.identify(new IllegalArgumentException(cause), null)).isEqualTo(saved);
            var extra = new IllegalStateException("not retained");
            assertThat(ErrorOccurrences.identify(extra, null)).isNotEqualTo(ErrorOccurrences.identify(extra, null));
        }
    }
}
