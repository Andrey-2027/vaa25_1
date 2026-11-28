package org.ipro.utr.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.contextmenu.MenuItem;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.menubar.MenuBar;
import com.vaadin.flow.component.menubar.MenuBarVariant;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.server.streams.DownloadEvent;
import org.ipro.filtergrid.grouping.GroupAggregation;
import org.ipro.filtergrid.projection.ColumnMeta;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.filtergrid.projection.SortKey;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryLimits;
import org.ipro.query.model.QueryParameterKind;
import org.ipro.query.model.QuerySource;
import org.ipro.query.ui.editor.QueryDraft;
import org.ipro.query.ui.editor.ReportQueryEditor;
import org.ipro.query.ui.grid.QueryGridPanel;
import org.ipro.query.ui.grid.QueryGridSpec;
import org.ipro.query.ui.grid.QueryGridState;
import org.ipro.query.ui.parameters.QueryParametersEditor;
import org.ipro.utr.UtrDocument;
import org.ipro.utr.UtrEditorSession;
import org.ipro.utr.UtrExportService;
import org.ipro.utr.UtrStoreException;
import org.ipro.utr.UtrVisibility;
import org.springframework.security.access.AccessDeniedException;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** FQ-5: document header, separate toolbar, Result/Query tabs and the shared viewing core. */
public final class UtrEditorPanel extends VerticalLayout {
    private final UtrUiEnvironment env;
    private final UtrEditorSession session;
    private final boolean editorMode;
    private final LongConsumer persisted;
    private final String draftKey = UUID.randomUUID().toString();
    private final Span title = new Span();
    private final Span visibility = new Span();
    private final Span dirty = new Span("Не сохранено");
    private final Div banner = new Div();
    private final Tab resultTab = new Tab("Результат");
    private final Tab queryTab = new Tab("Запрос");
    private final Tabs tabs = new Tabs(resultTab, queryTab);
    private final Div resultSlot = new Div();
    private final Div querySlot = new Div();
    private final Button save = new Button("Сохранить", new Icon(VaadinIcon.CHECK), event -> save());
    private final Button parameters = new Button("Параметры отчёта…", event -> parametersDialog());
    private final MenuItem modeItem;
    private final MenuItem propertiesItem;
    private final MenuItem linkItem;
    private final MenuItem anotherItem;
    private Runnable openAnother;
    private Runnable changeListener = () -> { };
    private final MenuItem columnsItem;
    private final MenuItem groupingItem;
    private final MenuItem totalsItem;
    private final MenuItem excelItem;
    private final MenuItem csvItem;
    private final MenuBar more;
    private ReportQueryEditor queryEditor;
    private QueryGridPanel panel;
    private QueryGridState renderedBaseline;
    private org.ipro.metadata.GridViewState originalLayout;
    private boolean loading;

    public UtrEditorPanel(UtrUiEnvironment env, LongConsumer persisted) {
        this(env, persisted, true);
    }

    public UtrEditorPanel(UtrUiEnvironment env, LongConsumer persisted, boolean editorMode) {
        this.env = Objects.requireNonNull(env);
        this.persisted = Objects.requireNonNull(persisted);
        this.editorMode = editorMode;
        session = new UtrEditorSession(env.files(), env.compiler(), env.user(), editorMode, env.canManage());
        setSizeFull(); setPadding(false); setSpacing(false);
        addClassName("utr-editor");
        getStyle().set("min-height", "0").set("border", "1px solid var(--lumo-contrast-10pct)")
                .set("border-radius", "var(--lumo-border-radius-m)").set("overflow", "hidden");
        title.getStyle().set("font-size", "var(--lumo-font-size-l)").set("font-weight", "600");
        visibility.getStyle().set("border", "1px solid var(--lumo-contrast-20pct)").set("border-radius", "999px")
                .set("padding", "2px 9px").set("font-size", "var(--lumo-font-size-s)");
        dirty.getStyle().set("color", "var(--lumo-warning-text-color)").set("font-size", "var(--lumo-font-size-s)");
        var heading = new HorizontalLayout(new Icon(VaadinIcon.TABLE), title);
        if (editorMode) heading.add(visibility, dirty);
        heading.setAlignItems(Alignment.CENTER); heading.setWrap(true);
        heading.getStyle().set("padding", "var(--lumo-space-s) var(--lumo-space-m)");
        tabs.setWidthFull();
        tabs.addSelectedChangeListener(event -> selectTab());
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        var refresh = new Button("Обновить", new Icon(VaadinIcon.REFRESH), event -> refresh());
        refresh.addThemeVariants(ButtonVariant.LUMO_SMALL);
        parameters.addThemeVariants(ButtonVariant.LUMO_SMALL);
        more = new MenuBar(); more.addThemeVariants(MenuBarVariant.LUMO_TERTIARY, MenuBarVariant.LUMO_SMALL);
        var menu = more.addItem("Ещё").getSubMenu();
        columnsItem = menu.addItem("Колонки…", event -> { if (panel != null) panel.openColumnsDialog(); });
        groupingItem = menu.addItem("Группировка", event -> { if (panel != null) panel.setGroupingOpen(!panel.isGroupingOpen()); });
        totalsItem = menu.addItem("Итоги…", event -> { if (panel != null) panel.openTotalsDialog(); });
        modeItem = menu.addItem("Режим загрузки…", event -> modeDialog());
        propertiesItem = menu.addItem("Свойства…", event -> propertiesDialog());
        linkItem = menu.addItem("Скопировать ссылку", event -> copyLink());
        anotherItem = menu.addItem("Открыть ещё одной вкладкой", event -> {
            try { if (session.saved() != null && openAnother != null) openAnother.run(); }
            catch (RuntimeException failure) { failure(failure); }
        });
        anotherItem.setVisible(false);
        var currentExcel = downloadLink();
        var fullExcel = downloadLink();
        var csv = downloadLink();
        excelItem = menu.addItem("Выгрузить в Excel");
        excelItem.getSubMenu().addItem("Текущие данные", event -> startDownload(currentExcel, UtrExportService.Format.XLSX, true));
        excelItem.getSubMenu().addItem("Все данные (с учётом группировки)",
                event -> startDownload(fullExcel, UtrExportService.Format.XLSX, false));
        csvItem = menu.addItem("Выгрузить в CSV", event -> startDownload(csv, UtrExportService.Format.CSV, false));
        excelItem.setEnabled(false);
        csvItem.setEnabled(false);
        var spacer = new Div();
        var toolbar = new HorizontalLayout(save, refresh, parameters, spacer);
        if (editorMode) toolbar.add(more);
        toolbar.setWidthFull(); toolbar.setAlignItems(Alignment.CENTER); toolbar.setWrap(true); toolbar.expand(spacer);
        toolbar.getStyle().set("padding", "var(--lumo-space-xs) var(--lumo-space-m)")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        banner.getElement().setAttribute("role", "alert");
        banner.getStyle().set("padding", "var(--lumo-space-s) var(--lumo-space-m)");
        banner.setVisible(false);
        for (var slot : List.of(resultSlot, querySlot)) {
            slot.setSizeFull();
            slot.getStyle().set("display", "flex").set("flex-direction", "column").set("min-height", "0");
        }
        querySlot.setVisible(false);
        var body = new VerticalLayout(resultSlot);
        if (editorMode) body.add(querySlot);
        body.setSizeFull(); body.setPadding(false); body.setSpacing(false); body.getStyle().set("min-height", "0");
        body.setFlexGrow(1, resultSlot);
        if (editorMode) body.setFlexGrow(1, querySlot);
        add(heading);
        if (editorMode) add(tabs, toolbar);
        add(banner, body, currentExcel, fullExcel, csv); setFlexGrow(1, body);
    }

    public void setChangeListener(Runnable listener) { changeListener = Objects.requireNonNull(listener); }
    public void setOpenAnother(Runnable action) { openAnother = action; updateHeader(); }

    public UtrEditorSession session() { return session; }
    public QueryGridPanel gridPanel() { return panel; }
    public ReportQueryEditor queryEditor() { ensureEditor(); return queryEditor; }

    public void newReport(QueryDefinition query) {
        loading = true;
        try { session.newReport(query); resetEditors(); }
        finally { loading = false; }
        if (query.jpql().isBlank() && query.visualQueryJson() == null) tabs.setSelectedTab(queryTab);
        else showResult();
        updateHeader();
    }

    public void open(long id) {
        loading = true;
        try { session.load(id); resetEditors(); }
        finally { loading = false; }
        if (editorMode && !session.editable()) throw new AccessDeniedException("Нет права редактировать отчёт");
        showResult();
        if (session.needsRepair() && session.editable()) note("Отчёт требует исправления", session.diagnostic());
        else if (session.editable() && !session.missingColumns().isEmpty()) note("Колонки больше нет в запросе",
                "Пропущено: " + String.join(", ", session.missingColumns()) + ". Сохраните отчёт, чтобы закрепить изменения.");
        updateHeader();
    }

    public boolean isDirty() { captureGrid(); return session.dirty(); }

    public void save() { saveDocument(); }

    /** A workspace closes the tab only after a successful save. */
    public boolean saveDocument() {
        if (!session.editable()) return false;
        try {
            syncQuery(); captureGrid();
            var saved = session.save();
            banner.setVisible(false); updateHeader(); persisted.accept(saved.entry().id());
            Notification.show("Отчёт сохранён");
            return true;
        } catch (RuntimeException failure) { failure(failure); return false; }
    }

    public void refresh() {
        try {
            var previous = panel;
            syncQuery(); showResult();
            // An attached new LAZY panel already runs on attach; do not execute it twice.
            if (panel != null && (panel == previous || panel.spec().mode() != ProjectionExecutionMode.LAZY
                    || panel.phase() == QueryGridPanel.Phase.NOT_RUN)) panel.refresh();
        } catch (RuntimeException failure) { failure(failure); }
    }

    private void resetEditors() {
        resultSlot.removeAll(); querySlot.removeAll();
        panel = null; queryEditor = null; renderedBaseline = null;
        banner.setVisible(false);
    }

    private void selectTab() {
        if (loading) return;
        try {
            boolean result = tabs.getSelectedTab() == resultTab;
            resultSlot.setVisible(result); querySlot.setVisible(!result);
            if (result) ensureResult(); else ensureEditor();
            updateHeader();
        } catch (RuntimeException failure) { failure(failure); }
    }

    private void showResult() {
        if (!editorMode) ensureResult();
        else if (tabs.getSelectedTab() != resultTab) tabs.setSelectedTab(resultTab);
        else selectTab();
    }

    private void ensureEditor() {
        if (!session.editable()) throw new AccessDeniedException("Откройте отчёт в редакторе с правом редактирования");
        if (queryEditor != null) return;
        queryEditor = env.editors().get();
        queryEditor.open(QueryDraft.of(session.document().query()));
        queryEditor.setChangeListener(draft -> {
            if (loading || !session.editable()) return;
            captureGrid();
            var old = session.document();
            var query = draft.definition();
            query = new QueryDefinition(query.jpql(), query.source(), query.visualQueryJson(), query.visualFilterJson(),
                    query.parameters(), old.query().limits());
            session.edit(new UtrDocument(old.title(), query, old.layout(), old.mode()));
            updateHeader();
        });
        queryEditor.setSizeFull(); querySlot.add(queryEditor);
    }

    private void syncQuery() {
        if (queryEditor == null || !session.editable()) return;
        queryEditor.getJpql();
        if (queryEditor.draft().source() == QuerySource.VISUAL) return;
        var used = new LinkedHashSet<>(queryEditor.usedParameterNames());
        var declared = queryEditor.draft().parameters().stream().flatMap(parameter ->
                parameter.kind() == QueryParameterKind.RANGE
                        ? Stream.of(parameter.fromBinding(), parameter.toBinding())
                        : Stream.of(parameter.name())).collect(Collectors.toSet());
        if (!used.equals(declared)) {
            var definitions = parameterEditor();
            queryEditor.replaceParameters(definitions.parameters());
        }
    }

    private QueryParametersEditor parameterEditor() {
        var types = queryEditor.parameterEntityTypes();
        var definitions = new QueryParametersEditor(env.grid().selection(), name -> types.getOrDefault(name, name), () -> { });
        definitions.setEntityTypes(types);
        definitions.refresh(queryEditor.draft().parameters(), queryEditor.usedParameterNames(),
                queryEditor.draft().source() == QuerySource.VISUAL, name -> null);
        return definitions;
    }

    private void parametersDialog() {
        if (!session.editable()) return;
        try {
            ensureEditor(); syncQuery();
            var definitions = parameterEditor();
            var dialog = new Dialog(); dialog.setHeaderTitle("Параметры отчёта");
            dialog.setWidth("min(1200px, 96vw)");
            var content = new Div(definitions);
            content.getStyle().set("max-height", "65vh").set("overflow", "auto");
            var error = new Span(); error.getElement().setAttribute("role", "alert");
            var apply = new Button("Применить", event -> {
                try {
                    if (!session.editable()) throw new AccessDeniedException(
                            "Настраивать параметры может только автор отчёта");
                    var problems = definitions.problems();
                    if (!problems.isEmpty()) { error.setText(String.join("; ", problems)); return; }
                    captureGrid();
                    queryEditor.replaceParameters(definitions.parameters());
                    dialog.close();
                    if (tabs.getSelectedTab() == resultTab) ensureResult();
                    updateHeader();
                } catch (RuntimeException failure) { error.setText(message(failure)); }
            });
            apply.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            dialog.add(content, error);
            dialog.getFooter().add(new Button("Отмена", event -> dialog.close()), apply);
            dialog.open();
        } catch (RuntimeException failure) { failure(failure); }
    }

    private void ensureResult() {
        syncQuery();
        var document = session.document();
        if (panel != null && panel.spec().query().equals(document.query()) && panel.spec().mode() == document.mode()) return;
        resultSlot.removeAll(); panel = null; renderedBaseline = null;
        if (document.query().jpql().isBlank() && document.query().visualQueryJson() == null) {
            resultSlot.add(new Span(session.editable() ? "Задайте запрос на вкладке «Запрос»." : "Отчёт требует исправления")); return;
        }
        if (session.needsRepair()) {
            resultSlot.add(new Span("Отчёт требует исправления")); return;
        }
        var saved = session.saved();
        String key = saved == null ? "utr.draft:" + draftKey : "utr." + saved.entry().id() + ":" + saved.revision();
        var spec = new QueryGridSpec(document.title(), key + ":" + document.query().hashCode(), document.query(),
                document.mode(), document.query().limits().maxRows(), null,
                QueryGridState.fromViewState(document.layout()), QueryGridSpec.Subject.REPORT);
        var gridEnvironment = env.grid();
        var guarded = new org.ipro.query.ui.grid.QueryGridEnvironment(gridEnvironment.projections().withReadAccess(
                () -> requireRunAccess(session.saved() == null ? null : session.saved().entry().id())),
                gridEnvironment.labels(), gridEnvironment.selection(), gridEnvironment.tasks(),
                gridEnvironment.history(), gridEnvironment.user());
        var created = new QueryGridPanel(guarded, spec);
        panel = created; originalLayout = document.layout();
        created.setReferenceOpener(env.references());
        if (session.editable()) {
            created.setDetailsVisible(true);
        } else if (!editorMode) {
            created.configureReportViewer(more);
        }
        created.addGridListener(grid -> {
            if (loading || created != panel) return;
            if (session.editable() && grid.isPresent() && renderedBaseline == null) renderedBaseline = created.captureState();
            updateHeader();
        });
        created.addStateListener(() -> { if (!loading && created == panel) { captureGrid(); updateHeader(); } });
        resultSlot.add(created);
    }

    private void captureGrid() {
        if (!session.editable() || loading || panel == null || renderedBaseline == null || panel.grid().isEmpty()
                || !panel.spec().query().equals(session.document().query()) || panel.spec().mode() != session.document().mode()) return;
        var state = panel.captureState();
        var layout = state.equals(renderedBaseline) ? originalLayout : state.toViewState();
        var old = session.document();
        session.edit(new UtrDocument(old.title(), old.query(), layout, old.mode()));
    }

    private void updateHeader() {
        title.setText(session.document().title());
        boolean editable = session.editable();
        visibility.setVisible(!env.files().hasDocumentPermissions());
        visibility.setText(session.visibility() == UtrVisibility.AUTHOR ? "Только я"
                : editable ? "Общий" : "Общий · автор " + session.saved().entry().author());
        dirty.setVisible(editable && (session.saved() == null || session.dirty()));
        save.setVisible(editable); modeItem.setVisible(editable); propertiesItem.setVisible(editable);
        parameters.setVisible(editable);
        groupingItem.setVisible(editable); totalsItem.setVisible(editable);
        linkItem.setVisible(editable);
        linkItem.setEnabled(session.saved() != null);
        anotherItem.setVisible(editable && openAnother != null);
        anotherItem.setEnabled(openAnother != null && session.saved() != null);
        boolean gridReady = panel != null && panel.grid().isPresent();
        columnsItem.setEnabled(gridReady); groupingItem.setEnabled(gridReady); totalsItem.setEnabled(gridReady);
        excelItem.setEnabled(gridReady);
        csvItem.setEnabled(gridReady);
        if (session.dirty()) getElement().setAttribute("data-dirty", "true");
        else getElement().removeAttribute("data-dirty");
        changeListener.run();
    }

    private static Anchor downloadLink() {
        var anchor = new Anchor();
        anchor.getStyle().set("display", "none");
        return anchor;
    }

    private void startDownload(Anchor anchor, UtrExportService.Format format, boolean current) {
        anchor.setHref(event -> writeDownload(event, format, current));
        anchor.getElement().callJsFunction("click");
    }

    private void writeDownload(DownloadEvent event, UtrExportService.Format format, boolean current) throws IOException {
        try (var export = env.exports().prepare(format, () -> downloadRequest(event, format, current))) {
            String name = export.title().replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_").strip();
            if (name.isBlank()) name = "Табличный отчёт";
            event.setFileName(name + "." + format.extension());
            event.setContentType(format.contentType());
            event.getResponse().setHeader("Cache-Control", "no-store");
            export.write(event.getOutputStream());
        } catch (RuntimeException failure) {
            event.getResponse().setStatus(failure instanceof AccessDeniedException ? 403 : 409);
            event.getUI().access(() -> Notification.show(downloadMessage(failure)));
        }
    }

    private UtrExportService.Request downloadRequest(DownloadEvent event, UtrExportService.Format format, boolean current) {
        var request = new AtomicReference<UtrExportService.Request>();
        event.getUI().accessSynchronously(() -> {
            if (getUI().orElse(null) != event.getUI()) throw new AccessDeniedException("Отчёт закрыт");
            String user = env.user().get();
            requireRunAccess(session.saved() == null ? null : session.saved().entry().id());
            if (panel == null) throw new IllegalStateException("Сначала выполните отчёт");
            var snapshot = panel.exportSnapshot(current, env.exports().maxRows());
            if (!Objects.equals(user, snapshot.context().user())) throw new AccessDeniedException("Выполните отчёт заново");
            var layout = snapshot.layout();
            var metadata = snapshot.columns().stream().collect(Collectors.toMap(ColumnMeta::key, Function.identity()));
            List<UtrExportService.Column> columns = layout.columns().stream().filter(column -> metadata.containsKey(column.alias()))
                    .map(column -> exportColumn(metadata.get(column.alias()), column.title())).toList();
            var byAlias = columns.stream().collect(Collectors.toMap(UtrExportService.Column::alias, Function.identity()));
            boolean grouped = !current && format == UtrExportService.Format.XLSX;
            List<UtrExportService.Column> groups = grouped ? layout.groupLevels().stream().filter(metadata::containsKey)
                    .map(alias -> byAlias.getOrDefault(alias, exportColumn(metadata.get(alias), null))).toList() : List.of();
            var aggregates = layout.groupAggregates().stream().filter(value -> byAlias.containsKey(value.alias()))
                    .map(value -> new GroupAggregation(value.alias(), byAlias.get(value.alias()).title(), value.function())).toList();
            var sorts = layout.sort().stream().map(sort -> new SortKey(sort.alias(), sort.descending()
                    ? org.ipro.filtergrid.projection.SortDirection.DESC : org.ipro.filtergrid.projection.SortDirection.ASC)).toList();
            request.set(new UtrExportService.Request(session.document().title(), snapshot.query(), snapshot.context(),
                    snapshot.values(), snapshot.filter(), sorts, columns, groups, aggregates, snapshot.loadedRows(),
                    env.grid().labels()::label));
        });
        return request.get();
    }

    private void requireRunAccess(Long id) {
        if (id != null) {
            try {
                env.files().find(id);
            } catch (UtrStoreException unavailable) {
                throw new AccessDeniedException("Отчёт не найден или недоступен", unavailable);
            }
        } else if (!env.canManage().getAsBoolean()) {
            throw new AccessDeniedException("Нет права запускать черновик отчёта");
        }
    }

    private static UtrExportService.Column exportColumn(ColumnMeta meta, String title) {
        return new UtrExportService.Column(meta.key(), Objects.requireNonNullElse(title, meta.header()), meta.referenceType());
    }

    private void propertiesDialog() {
        if (!session.editable()) return;
        var dialog = new Dialog(); dialog.setHeaderTitle("Свойства отчёта"); dialog.setWidth("min(520px, 95vw)");
        var name = new TextField("Название"); name.setMaxLength(200); name.setWidthFull(); name.setValue(session.document().title());
        var description = new TextArea("Описание"); description.setMaxLength(1000); description.setWidthFull(); description.setValue(session.description());
        var visibility = new RadioButtonGroup<UtrVisibility>("Видимость");
        visibility.setItems(UtrVisibility.AUTHOR, UtrVisibility.ALL);
        visibility.setItemLabelGenerator(value -> value == UtrVisibility.AUTHOR ? "Только я" : "Все");
        visibility.setValue(session.visibility());
        visibility.setVisible(!env.files().hasDocumentPermissions());
        var error = new Span();
        var apply = new Button("Применить", event -> {
            try { session.properties(name.getValue(), description.getValue(), visibility.getValue()); updateHeader(); dialog.close(); }
            catch (RuntimeException failure) { error.setText(message(failure)); }
        });
        apply.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dialog.add(name, description, visibility, error);
        dialog.getFooter().add(new Button("Отмена", event -> dialog.close()), apply); dialog.open();
    }

    private void modeDialog() {
        if (!session.editable()) return;
        var dialog = new Dialog(); dialog.setHeaderTitle("Режим загрузки");
        var mode = new RadioButtonGroup<ProjectionExecutionMode>();
        mode.setItems(ProjectionExecutionMode.LAZY, ProjectionExecutionMode.HYBRID, ProjectionExecutionMode.IN_MEMORY);
        mode.setItemLabelGenerator(value -> switch (value) {
            case LAZY -> "Постранично"; case HYBRID -> "Первые N строк"; case IN_MEMORY -> "Целиком в памяти";
        });
        mode.setValue(session.document().mode());
        var rows = new IntegerField("Количество строк"); rows.setMin(1); rows.setMax(env.inMemoryLimit());
        rows.setValue(Math.min(session.document().query().limits().maxRows(), env.inMemoryLimit()));
        rows.setVisible(mode.getValue() == ProjectionExecutionMode.HYBRID);
        mode.addValueChangeListener(event -> rows.setVisible(event.getValue() == ProjectionExecutionMode.HYBRID));
        var error = new Span();
        var apply = new Button("Применить", event -> {
            try {
                if (mode.getValue() == ProjectionExecutionMode.HYBRID
                        && (rows.getValue() == null || rows.getValue() < 1 || rows.getValue() > env.inMemoryLimit())) {
                    throw new IllegalArgumentException("Укажите предел от 1 до " + env.inMemoryLimit());
                }
                syncQuery(); captureGrid();
                var old = session.document(); var query = old.query();
                int limit = mode.getValue() == ProjectionExecutionMode.HYBRID ? rows.getValue() : QueryLimits.DEFAULT_MAX_ROWS;
                query = new QueryDefinition(query.jpql(), query.source(), query.visualQueryJson(), query.visualFilterJson(),
                        query.parameters(), new QueryLimits(limit, query.limits().timeoutMs()));
                session.edit(new UtrDocument(old.title(), query, old.layout(), mode.getValue()));
                dialog.close(); showResult(); updateHeader();
            } catch (RuntimeException failure) { error.setText(message(failure)); }
        });
        apply.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dialog.add(mode, rows, new Span("Целиком в памяти: до " + env.inMemoryLimit() + " строк."), error);
        dialog.getFooter().add(new Button("Отмена", event -> dialog.close()), apply); dialog.open();
    }

    private void copyLink() {
        if (session.saved() == null) return;
        String link = env.links().apply(session.saved().entry().id());
        getUI().ifPresent(ui -> ui.getPage().executeJs("navigator.clipboard.writeText($0)", link));
        Notification.show("Ссылка скопирована");
    }

    public void confirmLeave(Runnable proceed, Runnable cancel) {
        if (!isDirty()) { proceed.run(); return; }
        var dialog = new ConfirmDialog(); dialog.setHeader("Есть несохранённые изменения");
        dialog.setText("Изменения отчёта не сохранены. Уйти без сохранения?");
        dialog.setCancelable(true); dialog.setCancelText("Остаться"); dialog.setConfirmText("Уйти без сохранения");
        dialog.addCancelListener(event -> cancel.run());
        dialog.addConfirmListener(event -> proceed.run()); dialog.open();
    }

    private void failure(RuntimeException failure) {
        if (failure instanceof UtrStoreException store && store.code() == UtrStoreException.Code.CONFLICT) {
            note("Отчёт изменён в другом окне", "Черновик остался в редакторе. Перечитывание заменит его сохранённой версией.");
            banner.add(new Button("Перечитать", event -> {
                try { open(session.saved().entry().id()); } catch (RuntimeException error) { failure(error); }
            }));
        } else note("Не удалось выполнить действие", session.editable() || failure instanceof UtrStoreException
                ? message(failure) : "Отчёт требует исправления. Обратитесь к автору.");
        updateHeader();
    }

    private void note(String title, String text) {
        banner.removeAll(); var heading = new Span(title); heading.getStyle().set("font-weight", "600");
        banner.add(heading);
        if (text != null && !text.isBlank()) banner.add(new Span(" " + text));
        banner.getStyle().set("background", "var(--lumo-contrast-5pct)"); banner.setVisible(true);
    }

    private static String message(RuntimeException failure) {
        return failure.getMessage() == null ? "Повторите действие." : failure.getMessage();
    }

    private String downloadMessage(RuntimeException failure) {
        return session.editable() || failure instanceof UtrExportService.Refused
                ? message(failure) : "Не удалось выгрузить отчёт. Выполните его снова или обратитесь к автору.";
    }
}
