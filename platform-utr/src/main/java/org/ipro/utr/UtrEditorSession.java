package org.ipro.utr;

import org.ipro.filtergrid.projection.ColumnMeta;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.query.QueryLayoutReconciler;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.model.QueryDefinition;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** A document draft. Execution values and loaded rows never become part of this session. */
public final class UtrEditorSession {
    private record Snapshot(UtrDocument document, String description, UtrVisibility visibility) { }
    private final UtrFileStore store;
    private final QueryProjectionCompiler compiler;
    private final Supplier<String> user;
    private final boolean editorMode;
    private final BooleanSupplier canManage;
    private UtrFileStore.Saved saved;
    private Snapshot current;
    private Snapshot baseline;
    private List<String> missingColumns = List.of();
    private boolean needsRepair;
    private String diagnostic;

    public UtrEditorSession(UtrFileStore store, QueryProjectionCompiler compiler, Supplier<String> user) {
        this(store, compiler, user, true);
    }

    public UtrEditorSession(UtrFileStore store, QueryProjectionCompiler compiler, Supplier<String> user, boolean editorMode) {
        this(store, compiler, user, editorMode, () -> true);
    }

    public UtrEditorSession(UtrFileStore store, QueryProjectionCompiler compiler, Supplier<String> user,
                            boolean editorMode, BooleanSupplier canManage) {
        this.store = Objects.requireNonNull(store);
        this.compiler = Objects.requireNonNull(compiler);
        this.user = Objects.requireNonNull(user);
        this.editorMode = editorMode;
        this.canManage = Objects.requireNonNull(canManage);
        initializeDraft(new QueryDefinition("", null, null, null, List.of()));
    }

    public void newReport(QueryDefinition query) {
        if (!editorMode || !canManage.getAsBoolean()) throw new AccessDeniedException("Нет права создавать отчёты UTR");
        initializeDraft(query);
    }

    private void initializeDraft(QueryDefinition query) {
        saved = null;
        current = new Snapshot(new UtrDocument("Новый табличный отчёт", query, null, ProjectionExecutionMode.LAZY),
                "", UtrVisibility.AUTHOR);
        baseline = current;
        missingColumns = List.of();
        needsRepair = false;
        diagnostic = null;
    }

    public void load(long id) {
        var opened = store.open(id);
        saved = opened.saved();
        current = new Snapshot(saved.document(), saved.entry().description(), saved.entry().visibility());
        baseline = current;
        missingColumns = opened.missingColumns();
        needsRepair = opened.needsRepair();
        diagnostic = opened.diagnostic();
    }

    public UtrDocument document() { return current.document(); }
    public String description() { return current.description(); }
    public UtrVisibility visibility() { return current.visibility(); }
    public UtrFileStore.Saved saved() { return saved; }
    public List<String> missingColumns() { return missingColumns; }
    public boolean needsRepair() { return needsRepair; }
    public String diagnostic() { return diagnostic; }
    public boolean author() { return saved == null || saved.entry().author().equals(user.get()); }
    public boolean editable() {
        if (!editorMode) return false;
        if (saved != null && store.hasDocumentPermissions()) return store.canEdit(saved.entry());
        return canManage.getAsBoolean() && author();
    }

    public boolean dirty() {
        return editable() && (!current.equals(baseline) || !missingColumns.isEmpty()
                || saved == null && (!document().query().jpql().isBlank() || document().query().visualQueryJson() != null));
    }

    /** Execution controls belong to the grid. Only the editor can change the document draft. */
    public void edit(UtrDocument document) {
        requireEditor();
        Objects.requireNonNull(document);
        boolean queryChanged = !document.query().equals(document().query());
        current = new Snapshot(document, description(), visibility());
        if (queryChanged) { needsRepair = false; diagnostic = null; }
    }

    public void properties(String title, String description, UtrVisibility visibility) {
        requireEditor();
        current = new Snapshot(new UtrDocument(title, document().query(), document().layout(), document().mode()),
                Objects.requireNonNullElse(description, "").strip(), Objects.requireNonNull(visibility));
    }

    /** Structure validation does not require values for mandatory launch parameters. */
    public void reconcile() {
        requireEditor();
        var aliases = compiler.describe(document().query()).stream().map(ColumnMeta::key).collect(Collectors.toSet());
        var result = QueryLayoutReconciler.reconcile(document().layout(), aliases);
        missingColumns = result.missingColumns();
        current = new Snapshot(new UtrDocument(document().title(), document().query(), result.layout(), document().mode()),
                description(), visibility());
        needsRepair = false;
        diagnostic = null;
    }

    public UtrFileStore.Saved save() {
        requireEditor();
        reconcile();
        var next = saved == null ? store.create(document(), description(), visibility())
                : store.update(saved.entry().id(), saved.revision(), document(), description(), visibility());
        adopt(next);
        return next;
    }

    public void reload() {
        if (saved == null) throw new IllegalStateException("Отчёт ещё не сохранён");
        load(saved.entry().id());
    }

    private void adopt(UtrFileStore.Saved next) {
        saved = next;
        current = new Snapshot(next.document(), next.entry().description(), next.entry().visibility());
        baseline = current;
        missingColumns = List.of();
        needsRepair = false;
        diagnostic = null;
    }

    private void requireEditor() {
        if (!editable()) throw new AccessDeniedException("Изменять отчёт можно только в редакторе с правом редактирования");
    }
}
