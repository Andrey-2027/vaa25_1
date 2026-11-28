package org.ipro.form.builtin;

import com.vaadin.flow.data.provider.Query;
import java.util.ArrayList;
import java.util.List;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.BaseService;
import org.ipro.metadata.EntityMetadataInfo;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.core.Operation;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.TelemetryBridge;
import org.ipro.telemetry.core.TelemetryService;
import org.ipro.telemetry.core.TreeJsonRenderer;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListPageTelemetryTest {
    static class Row extends BaseEntity { }

    @Test void lazyReadsAndRefreshMeasureTheActualReaderAndKeepFailures() throws Exception {
        EntityMetadataInfo metadata = mock(EntityMetadataInfo.class);
        doReturn(Row.class).when(metadata).getEntityClass();
        when(metadata.getListColumnPaths()).thenReturn(List.of());
        ListForm<Row, Long> form = new ListForm<>(metadata, mock(BaseService.class));
        List<Operation> operations = new ArrayList<>();
        var context = new OperationContext(new PerfCounterStore(60), () -> "test", operations::add, 500);
        var bridgeField = TelemetryBridge.class.getDeclaredField("telemetry");
        bridgeField.setAccessible(true);
        var previous = (org.ipro.telemetry.api.Telemetry) bridgeField.get(null);
        TelemetryBridge.set(new TelemetryService(context));
        try {
            form.setPageReader((spec, tree, filters, opaque, page, fetch) -> new PageImpl<>(List.of(), page, 40));
            operations.clear();
            form.getGrid().getDataProvider().fetch(new Query<>(20, 10, List.of(), null, null)).toList();
            assertThat(operations).isNotEmpty();
            var measured = OperationDetailsReader.read(TreeJsonRenderer.render(operations.getLast()));
            assertThat(measured.root().name()).isEqualTo("listPage:Row");
            assertThat(measured.root().context()).containsEntry("offset", "20").containsEntry("pageSize", "10");
            operations.clear();
            form.refresh();
            assertThat(operations).noneSatisfy(op -> assertThat(op.getName()).startsWith("refresh:"));
            form.setPageReader((spec, tree, filters, opaque, page, fetch) -> { throw new IllegalStateException("reader failed"); });
            operations.clear();
            assertThatThrownBy(() -> form.getGrid().getDataProvider().fetch(new Query<>()).toList())
                    .isInstanceOf(IllegalStateException.class).hasMessage("reader failed");
            assertThat(operations.getLast().getErrorMessage()).contains("reader failed");
        } finally {
            TelemetryBridge.set(previous);
        }
    }
}
