package org.ipro.utr.ui;

import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.ui.editor.ReportQueryEditor;
import org.ipro.query.ui.grid.QueryGridEnvironment;
import org.ipro.query.ui.grid.QueryReferenceOpener;
import org.ipro.utr.UtrFileStore;
import org.ipro.utr.UtrExportService;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/** Application adapters for a UTR screen; the module does not depend on application forms. */
public record UtrUiEnvironment(UtrFileStore files, QueryProjectionCompiler compiler, QueryGridEnvironment grid,
                               Supplier<ReportQueryEditor> editors, QueryReferenceOpener references,
                               Supplier<String> user, LongFunction<String> links, int inMemoryLimit,
                               UtrExportService exports, BooleanSupplier canManage) {
    public UtrUiEnvironment {
        Objects.requireNonNull(files); Objects.requireNonNull(compiler); Objects.requireNonNull(grid);
        Objects.requireNonNull(editors); Objects.requireNonNull(references); Objects.requireNonNull(user);
        Objects.requireNonNull(links);
        Objects.requireNonNull(exports);
        Objects.requireNonNull(canManage);
        if (inMemoryLimit < 1) throw new IllegalArgumentException("inMemoryLimit");
    }
}
