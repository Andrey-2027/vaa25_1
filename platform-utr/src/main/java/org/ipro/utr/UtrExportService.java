package org.ipro.utr;

import jakarta.persistence.Tuple;
import org.ipro.filtergrid.filter.FilterNode;
import org.ipro.filtergrid.grouping.GroupAggregation;
import org.ipro.filtergrid.projection.ExecutionContext;
import org.ipro.filtergrid.projection.ProjectionColumnResolver;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.filtergrid.projection.ProjectionFilterCompiler;
import org.ipro.filtergrid.projection.SortKey;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.ReportContext;
import org.ipro.query.ReportProjectionReads;
import org.ipro.query.ReportRunQuota;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryLimits;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Reads UTR rows through the same guarded projection path used by the report screen. */
public final class UtrExportService {
    public enum Format {
        XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        CSV("csv", "text/csv; charset=UTF-8");

        private final String extension;
        private final String contentType;

        Format(String extension, String contentType) {
            this.extension = extension;
            this.contentType = contentType;
        }

        public String extension() { return extension; }
        public String contentType() { return contentType; }
    }

    public record Column(String alias, String title, Class<?> referenceType) {}

    /** A user-facing refusal that is safe to show on the execution screen. */
    public static final class Refused extends IllegalStateException {
        private Refused(String message) { super(message); }
    }

    /** loadedRows is present only for the current result of a materialized report. */
    public record Request(String title, QueryDefinition query, ReportContext context, Map<String, Object> values,
                          FilterNode filter, List<SortKey> sorts, List<Column> columns, List<Column> groups,
                          List<GroupAggregation> aggregates, List<Tuple> loadedRows,
                          BiFunction<Class<?>, Long, String> referenceLabels) {}

    private final QueryProjectionCompiler compiler;
    private final ReportProjectionReads reads;
    private final ReportRunQuota quota;
    private final int maxRows;

    public UtrExportService(QueryProjectionCompiler compiler, ReportProjectionReads reads, ReportRunQuota quota,
                            int maxRows) {
        this.compiler = Objects.requireNonNull(compiler);
        this.reads = Objects.requireNonNull(reads);
        this.quota = Objects.requireNonNull(quota);
        // Three group headers per data row is the upper bound in the report layout.
        if (maxRows < 1 || maxRows > 250_000) throw new IllegalArgumentException("app.utr.export.max-rows: 1–250000");
        this.maxRows = maxRows;
    }

    public int maxRows() { return maxRows; }

    /** Validate and read before committing download headers. The caller closes the export to release the slot. */
    public Prepared prepare(Format format, Supplier<Request> snapshot) {
        var slot = quota.tryAcquire(0);
        if (slot == null) throw new Refused(quota.busyMessage());
        try {
            Request request = snapshot.get();
            if (request.columns().isEmpty()) throw new Refused("Нет видимых колонок для выгрузки");
            var rows = request.loadedRows() == null ? read(request) : request.loadedRows();
            if (rows.size() > maxRows) {
                throw new Refused("Выгрузка превышает предел " + maxRows + " строк. Уточните отборы.");
            }
            return new Prepared(format, request, rows, slot);
        } catch (RuntimeException | Error failure) {
            slot.release();
            throw failure;
        }
    }

    private List<Tuple> read(Request request) {
        var projection = compiler.compile("utr-export", request.query(), request.context(), request.values(),
                ProjectionExecutionMode.LAZY, 0, null);
        // One additional row distinguishes an exact fit from a result beyond the export limit.
        var limits = new QueryLimits(maxRows + 1, projection.limits().timeoutMs());
        var filter = new ProjectionFilterCompiler(new ProjectionColumnResolver(projection.definition()))
                .compile(request.filter(), projection.bindings());
        var context = new ExecutionContext(projection.bindings(), filter, 0, maxRows + 1, request.sorts());
        try (var path = reads.create(projection.definition(), limits)) {
            return path.strategy().fetch(context).stream().map(Tuple.class::cast).toList();
        }
    }

    public static final class Prepared implements AutoCloseable {
        private final Format format;
        private final Request request;
        private final List<Tuple> rows;
        private ReportRunQuota.Slot slot;

        private Prepared(Format format, Request request, List<Tuple> rows, ReportRunQuota.Slot slot) {
            this.format = format;
            this.request = request;
            this.rows = rows;
            this.slot = slot;
        }

        public String title() { return request.title(); }

        public void write(OutputStream output) throws IOException {
            if (slot == null) throw new IllegalStateException("Выгрузка закрыта");
            new UtrExportWriter(request, rows).write(format, output);
        }

        @Override
        public void close() {
            if (slot != null) {
                slot.release();
                slot = null;
            }
        }
    }
}
