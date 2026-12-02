package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.ipro.telemetry.api.OperationDetails.Origin;
import org.ipro.telemetry.api.OperationScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class OperationContextTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void nestedCallBelongsToItsActualParent() {
        OperationContext context = new OperationContext(new PerfCounterStore(60),
                () -> "admin", operation -> { }, 500);
        Operation root = (Operation) context.beginFrame("root");
        Frame serviceA = context.beginFrame("A");
        Frame serviceB = context.beginFrame("B");
        context.endFrame(serviceB, 60_000_000, null);
        context.endFrame(serviceA, 80_000_000, null);
        context.endFrame(root, 100_000_000, null);

        assertThat(root.getChildren()).containsExactly(serviceA);
        assertThat(serviceA.getChildren()).containsExactly(serviceB);
        assertThat(serviceB.getChildren()).isEmpty();
        assertThat(serviceA.getParentSpanId()).isEqualTo(root.getSpanId());
        assertThat(serviceB.getParentSpanId()).isEqualTo(serviceA.getSpanId());
        assertThat(serviceB.getSpanId()).isNotEqualTo(serviceA.getSpanId());
    }

    @Test
    void restoresOverwrittenMdcAndPreservesUnrelatedKeys() {
        MDC.put(MdcKeys.TRACE_ID, "incoming-trace");
        MDC.put(MdcKeys.USER, "caller");
        MDC.put(MdcKeys.OPERATION, "caller-operation");
        MDC.put(MdcKeys.ENTITY_ID, "original");
        MDC.put(MdcKeys.INSTANCE_ID, "external-instance");
        MDC.put(MdcKeys.RUN_ID, "external-run");
        MDC.put(MdcKeys.BUILD, "external-build");
        Map<String, String> expected = new HashMap<>(MDC.getCopyOfContextMap());
        OperationContext context = context(operation -> { }, 500);
        Operation root = (Operation) context.beginFrame("root");
        context.putContext(MdcKeys.ENTITY_ID, "first");
        context.putContext(MdcKeys.ENTITY_ID, "second");
        context.putContext("temporary", "value");
        MDC.put("requestTag", "keep");
        expected.put("requestTag", "keep");

        assertThat(root.getTraceId()).isEqualTo("incoming-trace");
        assertThat(MDC.get(MdcKeys.OPERATION_ID)).isEqualTo(root.getOperationId());
        assertThat(MDC.get(MdcKeys.INSTANCE_ID)).isEqualTo("test-installation");
        assertThat(MDC.get(MdcKeys.RUN_ID)).isEqualTo("test-run");
        assertThat(MDC.get(MdcKeys.BUILD)).isEqualTo("test-build");
        context.endFrame(root, 100_000_000, null);

        assertThat(MDC.getCopyOfContextMap()).isEqualTo(expected);
        assertThat(context.currentFrame()).isNull();
        assertThat(context.currentOperation()).isNull();
    }

    @Test
    void unknownBuildDoesNotInheritAnExternalBuildAndRestoresItAfterFailure() {
        var external = Map.of(MdcKeys.BUILD, "external-build", MdcKeys.RUN_ID, "external-run", "tag", "keep");
        MDC.setContextMap(external);
        var origin = new Origin("test-installation", "test-run", null);
        var context = new OperationContext(new PerfCounterStore(60), () -> "admin", operation -> {
            assertThat(operation.getOrigin()).isEqualTo(origin);
            assertThat(MDC.getCopyOfContextMap()).isEqualTo(external);
            throw new IllegalStateException("sink");
        }, 500, origin);

        var root = context.beginFrame("root");
        assertThat(MDC.get(MdcKeys.BUILD)).isNull();
        assertThat(MDC.get(MdcKeys.RUN_ID)).isEqualTo("test-run");
        assertThatThrownBy(() -> context.endFrame(root, 1_000_000, null)).hasMessage("sink");
        assertThat(MDC.getCopyOfContextMap()).isEqualTo(external);
    }

    @Test
    void reusedThreadStartsAnIndependentOperationInTheSameRun() {
        List<Operation> completed = new ArrayList<>();
        OperationContext context = context(completed::add, 500);
        Operation first = (Operation) context.beginFrame("first");
        first.addSql(1_000_000);
        context.endFrame(first, 2_000_000, null);
        Operation second = (Operation) context.beginFrame("second");
        context.endFrame(second, 3_000_000, null);

        assertThat(second.getOperationId()).isNotEqualTo(first.getOperationId());
        assertThat(second.getTraceId()).isNotEqualTo(first.getTraceId());
        assertThat(second.getOrigin()).isEqualTo(first.getOrigin());
        assertThat(second.getSqlCount()).isZero();
        assertThat(second.getChildren()).isEmpty();
        assertThat(completed).containsExactly(first, second);
        assertThat(MDC.get(MdcKeys.OPERATION_ID)).isNull();
    }

    @Test
    void frameLimitKeepsSqlCountsButMarksMissingChildAndUnknownSelfTime() {
        OperationContext context = context(operation -> { }, 2);
        Operation root = (Operation) context.beginFrame("root");
        Frame a = context.beginFrame("A");
        assertThat(context.beginFrame("B")).isNull();
        assertThat(context.currentFrame()).isSameAs(a);
        context.currentFrame().addSql(2_000_000);
        context.endFrame(a, 80_000_000, null);
        context.endFrame(root, 100_000_000, null);

        var details = OperationDetailsCalculator.calculate(root);
        assertThat(details.complete()).isFalse();
        assertThat(details.droppedFrames()).isEqualTo(1);
        assertThat(details.limitations()).contains("FRAME_LIMIT");
        assertThat(details.root().children().getFirst().selfMs()).isNull();
        assertThat(details.root().sql().count()).isEqualTo(1);
        assertThat(details.root().sql().totalMs()).isEqualTo(2.0);
    }

    @Test
    void closingRootWithAnOpenChildClearsTheThreadAndMarksIncompleteTree() {
        OperationContext context = context(operation -> { }, 500);
        Operation root = (Operation) context.beginFrame("root");
        context.beginFrame("unfinished");
        context.endFrame(root, 100_000_000, null);

        assertThat(context.currentFrame()).isNull();
        assertThat(context.currentOperation()).isNull();
        assertThat(OperationDetailsCalculator.calculate(root).limitations())
                .contains("UNBALANCED_FRAMES", "UNCLOSED_FRAME");
        Frame next = context.beginFrame("next");
        assertThat(next).isInstanceOf(Operation.class);
        context.endFrame(next, 1_000_000, null);
    }

    @Test
    void completionFailureDoesNotLeakOperationOrMdc() throws InterruptedException {
        MDC.put(MdcKeys.USER, "caller");
        OperationContext context = context(operation -> { throw new IllegalStateException("sink"); }, 500);
        Operation root = (Operation) context.beginFrame("root");

        assertThatThrownBy(() -> context.endFrame(root, 100_000_000, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(context.currentOperation()).isNull();
        assertThat(context.currentFrame()).isNull();
        assertThat(MDC.get(MdcKeys.USER)).isEqualTo("caller");
        assertThat(MDC.get(MdcKeys.OPERATION_ID)).isNull();
        assertThat(context.stopAcceptingAndWait(java.time.Duration.ZERO)).isZero();
    }

    @Test
    void scopeFailureAndRepeatedCloseProduceOneFailedOperation() {
        List<Operation> completed = new ArrayList<>();
        OperationContext context = context(completed::add, 500);
        OperationScope scope = context.beginOperation("save", Map.of(MdcKeys.ENTITY_ID, "12"));
        scope.fail(new IllegalArgumentException("invalid"));
        scope.close();
        scope.close();

        assertThat(completed).hasSize(1);
        assertThat(completed.getFirst().isFailed()).isTrue();
        assertThat(completed.getFirst().getErrorMessage()).contains("invalid");
        assertThat(MDC.get(MdcKeys.ENTITY_ID)).isNull();
    }

    private OperationContext context(OperationCompletionHandler handler, int limit) {
        return new OperationContext(new PerfCounterStore(60), () -> "admin", handler, limit,
                new Origin("test-installation", "test-run", "test-build"));
    }
}
