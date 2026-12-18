package org.ipro.telemetry.api;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class RegistryOperationsTest {
    @Test void v2RetainsObservedUnknownTimesAndMonotonicDurations() {
        var saved = RegistryOperations.read("""
                {"schemaVersion":2,"observed":{"action":true,"browser":false},"running":[
                {"operationId":"op","label":"report.generate","durationMs":123}],
                "lastCompleted":{"operationId":"done","label":"save","durationMs":42,"completedAt":null},"errorsLimited":true}
                """);
        assertThat(saved.state()).isEqualTo(RegistryOperations.State.AVAILABLE);
        assertThat(saved.actionObserved()).isTrue(); assertThat(saved.browserObserved()).isFalse();
        assertThat(saved.running().getFirst().durationMs()).isEqualTo(123);
        assertThat(saved.lastCompleted().completedAt()).isNull(); assertThat(saved.errorsLimited()).isTrue();
        assertThatThrownBy(() -> saved.running().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
    @Test void legacyAndUnsupportedVersionsNeverInventAbsentEvents() {
        assertThat(RegistryOperations.read("{\"schemaVersion\":1,\"running\":[]}").actionObserved()).isNull();
        var future = RegistryOperations.read("{\"schemaVersion\":99,\"observed\":{\"action\":false},\"running\":[]}");
        assertThat(future.state()).isEqualTo(RegistryOperations.State.UNSUPPORTED); assertThat(future.actionObserved()).isNull();
        assertThat(RegistryOperations.read(null).state()).isEqualTo(RegistryOperations.State.MISSING);
    }
    @Test void malformedAndOversizedEvidenceIsExplicitAndBounded() {
        for (String saved : List.of("[]", "{}", "null", "x", "{\"schemaVersion\":2,\"running\":false}",
                "{\"schemaVersion\":2,\"running\":[]}{\"secret\":1}", "x".repeat(8193),
                "{\"schemaVersion\":2,\"running\":[{\"label\":\"x\"}]}"))
            assertThat(RegistryOperations.read(saved).state()).as(saved.substring(0, Math.min(60,saved.length()))).isEqualTo(RegistryOperations.State.INVALID);
    }
    @Test void truncationIsExplicitAndNegativeDurationIsUnknown() {
        var item = "{\"operationId\":\"op\",\"label\":\"operation\",\"durationMs\":-1}";
        var saved = RegistryOperations.read("{\"schemaVersion\":1,\"running\":[" + String.join(",", java.util.Collections.nCopies(6,item)) + "]}");
        assertThat(saved.running()).hasSize(5); assertThat(saved.limited()).isTrue();
        assertThat(saved.running().getFirst().durationMs()).isNull();
    }
}
