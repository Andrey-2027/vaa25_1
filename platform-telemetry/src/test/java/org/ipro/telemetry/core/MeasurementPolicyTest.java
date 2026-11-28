package org.ipro.telemetry.core;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.TelemetryEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MeasurementPolicyTest {
    @Test void pageThresholdIs500AndFastPagesProduceNoDetailedEvent() {
        for (int millis : new int[]{499, 500, 501}) {
            EventSink sink = mock(EventSink.class);
            new SlowOperationHandler(200, 500, 5, sink).onOperationComplete(operation("listPage:Example", millis));
            if (millis < 500) verifyNoInteractions(sink);
            else {
                var event = ArgumentCaptor.forClass(TelemetryEvent.class);
                verify(sink).accept(event.capture());
                assertThat(event.getValue().level()).isEqualTo("WARN");
            }
        }
    }

    @Test void actionsRemainJournaledWithTheirOwnThreshold() {
        for (int millis : new int[]{499, 500}) {
            EventSink sink = mock(EventSink.class);
            Operation op = operation("open:Example", millis);
            op.setEventType(EventType.ACTION);
            new SlowOperationHandler(200, 500, 5, sink).onOperationComplete(op);
            var event = ArgumentCaptor.forClass(TelemetryEvent.class);
            verify(sink).accept(event.capture());
            assertThat(event.getValue().level()).isEqualTo(millis < 500 ? "INFO" : "WARN");
        }
    }

    @Test void serviceThresholdIsPreserved() {
        EventSink sink = mock(EventSink.class);
        new SlowOperationHandler(200, 500, 5, sink).onOperationComplete(operation("Service.read", 200));
        verify(sink).accept(any());
    }

    @Test void selfTestSuppressesOnlyDurationButKeepsErrorsAndOtherAnomalies() {
        EventSink sink = mock(EventSink.class);
        var handler = new SlowOperationHandler(200, 500, 5, sink);
        Operation op = operation("selftest:trace", 2000);
        op.recordContext("measurementKind", "selfTest");
        handler.onOperationComplete(op);
        verifyNoInteractions(sink);
        op.setErrorMessage("test failure");
        handler.onOperationComplete(op);
        verify(sink).acceptDurable(any());
        reset(sink);
        op.setErrorMessage(null);
        for (int i = 0; i < 5; i++) op.countSql("select example");
        handler.onOperationComplete(op);
        verify(sink).accept(any());
    }

    private Operation operation(String name, int millis) {
        Operation op = new Operation(name, "trace", "test", null);
        op.setDurationNanos(millis * 1_000_000L);
        return op;
    }

    @Test void legacyConstructorKeepsItsExplicitThreshold() {
        EventSink sink = mock(EventSink.class);
        Operation op = operation("open:Example", 200);
        op.setEventType(EventType.ACTION);
        new SlowOperationHandler(200, 5, sink).onOperationComplete(op);
        var event = ArgumentCaptor.forClass(TelemetryEvent.class);
        verify(sink).accept(event.capture());
        assertThat(event.getValue().level()).isEqualTo("WARN");
    }
}
