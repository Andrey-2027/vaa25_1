package org.ipro.telemetry.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.Measured;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.TraceLimits;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import static org.assertj.core.api.Assertions.assertThat;

class MeasurementTest {
    @Measured public static class Base { public String read() { return "ok"; } }
    @Measured public static class Concrete extends Base { }

    @Test void inheritedMethodThroughCglibNamesTheActualService() {
        List<Operation> operations = new ArrayList<>();
        var context = context(operations);
        var factory = new AspectJProxyFactory(new Concrete());
        factory.setProxyTargetClass(true);
        factory.addAspect(new ExecutionTimeAspect(context, false));
        Concrete proxy = factory.getProxy();
        assertThat(proxy.read()).isEqualTo("ok");
        assertThat(operations).hasSize(1);
        assertThat(operations.getFirst().getName()).isEqualTo("Concrete.read");
    }

    @Test void measurementIsNotAnUnconditionalActionAndKeepsContextInJson() {
        List<Operation> operations = new ArrayList<>();
        var context = context(operations);
        var telemetry = new TelemetryService(context);
        try (var scope = telemetry.beginMeasure("listPage:Example", Map.of("entity", "Example", "pageSize", "50"))) {
            assertThat(context.currentOperation().getEventType()).isEqualTo(EventType.PERF_METHOD);
        }
        var saved = OperationDetailsReader.read(TreeJsonRenderer.render(operations.getFirst()));
        assertThat(saved.root().context()).containsEntry("entity", "Example").containsEntry("pageSize", "50");
    }

    @Test void nestedMeasurementDoesNotOverwriteOuterEntity() {
        List<Operation> operations = new ArrayList<>();
        var context = context(operations);
        try (var outer = context.beginOperation("open", Map.of("entity", "Outer"))) {
            try (var inner = context.beginMeasure("listPage:Child", Map.of("entity", "Child"))) {
                assertThat(context.currentOperation().getContextValue("entity")).isEqualTo("Outer");
            }
        }
        var node = OperationDetailsReader.read(TreeJsonRenderer.render(operations.getFirst())).root().children().getFirst();
        assertThat(node.context()).containsEntry("entity", "Child");
    }

    @Test void boundsMeasurementContextBeforeItReachesTheRootAndMdc() {
        List<Operation> operations = new ArrayList<>();
        var context = new OperationContext(new PerfCounterStore(60), () -> "test", operations::add, 500,
                Operation.defaultOrigin(), new TraceLimits(2000, 4000, 4096));
        String prefix = "x".repeat(1023);
        try (var trace = MDC.putCloseable(MdcKeys.TRACE, "1");
             var scope = context.beginMeasure("read", Map.of("long", prefix + "😀" + "x".repeat(1_048_576)))) {
            var operation = context.currentOperation();
            assertThat(operation.isTraceActive()).isTrue();
            assertThat(operation.measurementContext()).containsEntry("long", prefix);
            assertThat(operation.getContextValue("long")).isEqualTo(prefix);
            assertThat(MDC.get("long")).isEqualTo(prefix);
        }
        assertThat(MDC.get("long")).isNull();
        String payload = TreeJsonRenderer.render(operations.getFirst(), true);
        assertThat(payload.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4096);
        var saved = OperationDetailsReader.read(payload);
        assertThat(saved.limitations()).contains("MEASUREMENT_CONTEXT_LIMIT");
        assertThat(saved.root().context()).containsEntry("long", prefix);
        assertThat(saved.root().selfMs()).isEqualTo(saved.root().durationMs());
    }

    @Test void contextUsesTheSameOperationBudgetAcrossFramesAndSql() {
        List<Operation> operations = new ArrayList<>();
        var context = new OperationContext(new PerfCounterStore(60), () -> "test", operations::add, 500,
                Operation.defaultOrigin(), new TraceLimits(2000, 4000, 5296));
        try (var trace = MDC.putCloseable(MdcKeys.TRACE, "1"); var root = context.beginOperation("read")) {
            var fields = new LinkedHashMap<String, String>();
            fields.put("escaped", "😀".repeat(350));
            fields.put("k".repeat(129), "too long");
            fields.put("long", "x".repeat(1024));
            for (int i = 0; i < 32; i++) fields.put("field" + i, "value");
            try (var child = context.beginMeasure("first", fields)) {
                var frame = context.currentFrame();
                assertThat(frame.measurementContext()).hasSize(32).containsKey("long").doesNotContainKeys("escaped", "field31");
                frame.addSql(1_000);
                frame.traceSql("select 1", 1_000);
                assertThat(frame.getTraceSqls()).isEmpty();
            }
            try (var child = context.beginMeasure("second", Map.of("long", "x".repeat(1024)))) {
                assertThat(context.currentFrame().measurementContext()).containsKey("long");
            }
            try (var child = context.beginMeasure("third", Map.of("long", "x".repeat(1024)))) {
                assertThat(context.currentFrame().measurementContext()).isEmpty();
            }
        }
        var saved = OperationDetailsReader.read(TreeJsonRenderer.render(operations.getFirst(), true));
        assertThat(saved.limitations()).contains("MEASUREMENT_CONTEXT_LIMIT");
        assertThat(saved.root().children().getLast().limitations()).contains("MEASUREMENT_CONTEXT_LIMIT");
        assertThat(saved.root().sql().count()).isEqualTo(1);
        assertThat(saved.sqlCapture().droppedExecutions()).isEqualTo(1);
    }

    private OperationContext context(List<Operation> operations) {
        return new OperationContext(new PerfCounterStore(60), () -> "test", operations::add, 500);
    }

    @Test void fastMeasurementReachesTheListPageAggregate() {
        var counters = new PerfCounterStore(60);
        var context = new OperationContext(counters, () -> "test", operation -> { }, 500);
        try (var scope = context.beginMeasure("listPage:Example", Map.of())) { }
        assertThat(counters.counters()).containsKey("listPage:Example");
    }
}
