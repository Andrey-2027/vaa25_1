package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.Measured;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.junit.jupiter.api.Test;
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
