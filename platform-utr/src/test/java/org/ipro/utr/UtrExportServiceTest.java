package org.ipro.utr;

import jakarta.persistence.Tuple;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.ipro.filtergrid.filter.FilterCondition;
import org.ipro.filtergrid.filter.FilterConditionNode;
import org.ipro.filtergrid.filter.FilterDataType;
import org.ipro.filtergrid.filter.FilterNode;
import org.ipro.filtergrid.filter.FilterOperator;
import org.ipro.filtergrid.grouping.GroupAggregation;
import org.ipro.filtergrid.projection.ColumnMeta;
import org.ipro.filtergrid.projection.DataType;
import org.ipro.filtergrid.projection.ExecutionContext;
import org.ipro.filtergrid.projection.ExecutionStrategy;
import org.ipro.filtergrid.projection.HqlQueryParts;
import org.ipro.filtergrid.projection.ProjectionDefinition;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.filtergrid.projection.SortDirection;
import org.ipro.filtergrid.projection.SortKey;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.QueryPresentationPlan;
import org.ipro.query.ReportContext;
import org.ipro.query.ReportProjectionReads;
import org.ipro.query.ReportRunQuota;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryLimits;
import org.ipro.utr.UtrExportService.Column;
import org.ipro.utr.UtrExportService.Format;
import org.ipro.utr.UtrExportService.Request;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UtrExportServiceTest {
    private final QueryProjectionCompiler compiler = mock(QueryProjectionCompiler.class);
    private final ReportProjectionReads reads = mock(ReportProjectionReads.class);
    private final ReportRunQuota quota = new ReportRunQuota(1);
    private final UtrExportService exports = new UtrExportService(compiler, reads, quota, 3);
    private final QueryDefinition query = new QueryDefinition("select x.name as name from Item x", null, null, null, List.of());
    private final ReportContext context = ReportContext.empty("alice");
    private final Column name = new Column("name", "Название", null);
    private final Column value = new Column("value", "Число", null);
    private final Column date = new Column("date", "Дата", null);
    private final Column group = new Column("team", "Цех", String.class);
    private final Column subgroup = new Column("zone", "Участок", null);

    @Test
    void workbookKeepsVisibleOrderAndTypesAndGroupsEvenWhenGroupingColumnsAreHidden() throws Exception {
        var first = tuple("=text", 2L, 9L, "1");
        var second = tuple("Строка", 3L, 9L, "2");
        var request = new Request("Название", query, context, Map.of(), null, List.of(), List.of(value, name, date),
                List.of(group, subgroup), List.of(new GroupAggregation("value", "Число", GroupAggregation.AggFunction.SUM)),
                List.of(first, second), (type, id) -> "Сборка");
        var bytes = file(Format.XLSX, request);
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var sheet = book.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("Число");
            assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("Цех: Сборка (2)");
            assertThat(sheet.getRow(1).getCell(1).getNumericCellValue()).isEqualTo(5);
            assertThat(sheet.getRow(2).getOutlineLevel()).isEqualTo(1);
            assertThat(sheet.getRow(3).getOutlineLevel()).isEqualTo(2);
            assertThat(sheet.getRow(3).getCell(1).getNumericCellValue()).isEqualTo(2);
            assertThat(sheet.getRow(3).getCell(2).getStringCellValue()).isEqualTo("=text");
            assertThat(sheet.getRow(3).getCell(3).getLocalDateTimeCellValue().toLocalDate()).isEqualTo(LocalDate.of(2026, 11, 19));
            assertThat(sheet.getRow(5).getCell(2).getStringCellValue()).isEqualTo("Строка");
        }
    }

    @Test
    void csvQuotesDelimitersAndNewlinesAndNeutralizesFormulaText() throws Exception {
        var request = request(List.of(tuple("строка,\"кавычка\"\nперенос", -42L, 9L, "1"),
                tuple(" =1+1", 1L, 9L, "1")), null);
        var csv = new String(file(Format.CSV, request), StandardCharsets.UTF_8);
        assertThat(csv).isEqualTo("\uFEFF\"Название\",\"Число\"\r\n\"строка,\"\"кавычка\"\"\nперенос\",\"-42\"\r\n\"' =1+1\",\"1\"\r\n");
    }

    @Test
    void serverExportUsesGuardedProjectionWithTheFilterSortAndOneExtraRowForTheLimit() {
        var definition = ProjectionDefinition.define("test")
                .queryParts(HqlQueryParts.builder().selectFrom("select x.name as name from Item x").build())
                .column(new ColumnMeta("name", "Название", DataType.STRING, true, true, true)).rowKey("name").build();
        var filters = FilterConditionNode.of(new FilterCondition("name", FilterOperator.EQ, "A", null, FilterDataType.TEXT));
        when(compiler.compile("utr-export", query, context, Map.of(), ProjectionExecutionMode.LAZY, 0, null))
                .thenReturn(new QueryProjectionCompiler.PreparedProjection(definition, Map.of(), QueryPresentationPlan.EMPTY,
                        QueryLimits.DEFAULT, null));
        var strategy = mock(ExecutionStrategy.class);
        when(reads.create(definition, new QueryLimits(4, QueryLimits.DEFAULT_TIMEOUT_MS)))
                .thenReturn(new ReportProjectionReads.ReadPath(strategy, null));
        doReturn(List.of(tuple("A", 1L, 9L, "1"))).when(strategy).fetch(any());

        try (var ignored = exports.prepare(Format.CSV, () -> request(null, filters))) {
            assertThat(quota.activeRuns()).isEqualTo(1);
        }
        var captured = ArgumentCaptor.forClass(ExecutionContext.class);
        verify(strategy).fetch(captured.capture());
        var read = captured.getValue();
        assertThat(read.limit()).isEqualTo(4);
        assertThat(read.sorts()).containsExactly(new SortKey("name", SortDirection.DESC));
        assertThat(read.compiledFilter().predicate()).contains("name");
        assertThat(read.compiledFilter().bindings()).containsValue("A");
        assertThat(quota.activeRuns()).isZero();
    }

    @Test
    void limitAndBusyQuotaRefuseBeforeCreatingAFileAndReleaseTheSlot() {
        var row = tuple("A", 1L, 9L, "1");
        assertThatThrownBy(() -> exports.prepare(Format.XLSX, () -> request(List.of(row, row, row, row), null)))
                .hasMessageContaining("предел 3 строк");
        assertThat(quota.activeRuns()).isZero();
        try (var ignored = exports.prepare(Format.XLSX, () -> request(List.of(row), null))) {
            assertThatThrownBy(() -> exports.prepare(Format.XLSX, () -> { throw new AssertionError("Quota before data"); }))
                    .hasMessageContaining("отчётов");
        }
        assertThat(quota.activeRuns()).isZero();
    }

    private Request request(List<Tuple> rows, FilterNode filter) {
        return new Request("Название", query, context, Map.of(), filter, List.of(new SortKey("name", SortDirection.DESC)),
                List.of(name, value), List.of(), List.of(), rows, (type, id) -> "Сборка");
    }

    private byte[] file(Format format, Request request) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var export = exports.prepare(format, () -> request)) {
            export.write(buffer);
        }
        return buffer.toByteArray();
    }

    private static Tuple tuple(String name, long amount, long team, String zone) {
        var row = mock(Tuple.class);
        when(row.get("name")).thenReturn(name);
        when(row.get("value")).thenReturn(amount);
        when(row.get("team")).thenReturn(team);
        when(row.get("zone")).thenReturn(zone);
        when(row.get("date")).thenReturn(LocalDate.of(2026, 11, 19));
        return row;
    }
}
