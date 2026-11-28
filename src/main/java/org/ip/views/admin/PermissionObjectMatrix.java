package org.ip.views.admin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import java.util.*;
import java.util.function.Consumer;
import org.ip.application.access.*;
import org.ipro.rls.c5.C5Operation;

/** One bounded metadata tree; ordinary draft updates do not refresh the provider or replace cells. */
public class PermissionObjectMatrix extends VerticalLayout {
    public enum Filter { ALL, ACCESS, CHANGED }
    /** View-only hierarchy node. Groups and API ancestors are never aggregate permission cells. */
    public record Row(String id, String title, PermissionObjectRow object) {
        public boolean group() { return object == null; }
    }
    private record CellKey(String rowId, PermissionBinding.Flag flag) { }
    private record DraftFlag(PermissionBinding.Authority authority, String key, PermissionBinding.Flag flag) { }
    private final PermissionWorkspace workspace;
    private final PermissionCatalog catalog;
    private final TextField search = new TextField();
    private final TreeGrid<Row> grid = new TreeGrid<>();
    private final TreeData<Row> tree = new TreeData<>();
    private final TreeDataProvider<Row> provider = new TreeDataProvider<>(tree);
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final Map<String, String> parents = new LinkedHashMap<>();
    private final Map<String, List<Row>> children = new LinkedHashMap<>();
    private final Map<CellKey, Set<PermissionCell>> mounted = new HashMap<>();
    private final Set<String> expanded = new LinkedHashSet<>();
    private final Map<Filter, Button> filters = new EnumMap<>(Filter.class);
    private final Span empty = new Span("Объекты не найдены");
    private Consumer<String> scopeNavigation = scope -> { };
    private PermissionStateService.Snapshot pending;
    private SubjectRef renderedSubject;
    private Map<PermissionBinding, PermissionCellState> states = Map.of();
    private Set<DraftFlag> changedFlags = Set.of();
    private Set<String> matches = Set.of();
    private Filter filter = Filter.ALL;
    private boolean active = true;
    private boolean changingExpansion;
    private PermissionAreas.Area area;
    private boolean hierarchyChanged;
    private final Map<String, Runnable> areaContexts = new HashMap<>();

    public void area(PermissionAreas.Area value) {
        if (Objects.equals(area, value)) return;
        if (area != null) areaContexts.put(area.id(), captureContext());
        area = value; hierarchyChanged = true; workspace.clearCellSelection();
        filter = Filter.ALL; search.clear();
        var restore = areaContexts.get(value.id());
        if (restore == null) render(); else restore.run();
    }
    private boolean inArea(PermissionObjectRow row) { return area == null || area.rowIds().contains(row.id()); }
    private boolean areaAncestor(String id) {
        if (area == null) return false;
        for (String current = groupKey(area.id()); current != null; current = parents.get(current)) if (current.equals(id)) return true;
        return false;
    }

    public PermissionObjectMatrix(PermissionWorkspace workspace, PermissionCatalog catalog) {
        this.workspace = workspace; this.catalog = catalog;
        setSizeFull(); setPadding(false); addClassName("permission-matrix");
        buildHierarchy();
        search.setPlaceholder("Поиск объектов"); search.setAriaLabel("Поиск объектов");
        search.setClearButtonVisible(true); search.setValueChangeMode(ValueChangeMode.LAZY); search.setId("permission-object-search");
        search.addValueChangeListener(event -> { workspace.clearCellSelection(); render(); });
        var toolbar = new HorizontalLayout(); toolbar.addClassName("permission-matrix-filters"); toolbar.setWrap(true);
        for (var value : Filter.values()) {
            var button = new Button(filterTitle(value), event -> filter(value));
            button.setId("permission-object-filter-" + value.name().toLowerCase(Locale.ROOT));
            button.addThemeVariants(ButtonVariant.LUMO_SMALL); filters.put(value, button); toolbar.add(button);
        }
        toolbar.add(search);
        grid.setId("permission-object-tree"); grid.setSizeFull(); grid.setSelectionMode(com.vaadin.flow.component.grid.Grid.SelectionMode.SINGLE);
        grid.addHierarchyColumn(Row::title).setHeader("Объект").setKey("object").setWidth("22em").setFlexGrow(1)
            .setTooltipGenerator(row -> row.group() ? row.title() : row.object().title());
        for (var flag : PermissionBinding.Flag.values()) {
            var column = grid.addComponentColumn(row -> operation(row, flag)).setKey(flag.name()).setFlexGrow(0)
                .setTextAlign(com.vaadin.flow.component.grid.ColumnTextAlign.CENTER);
            if (flag == PermissionBinding.Flag.UPDATE) {
                var header = new VerticalLayout(new Span("Создание и"), new Span("изменение"));
                header.setPadding(false); header.setSpacing(false); header.addClassName("permission-operation-header");
                column.setHeader(header).setWidth("10em");
            } else column.setHeader(flag == PermissionBinding.Flag.READ ? "Чтение" : "Удаление").setWidth("6.5em");
        }
        grid.addComponentColumn(this::scopeLinks).setHeader("Записи").setKey("scopes").setWidth("10em").setFlexGrow(0);
        grid.getColumns().forEach(column -> column.setResizable(true));
        grid.setDataProvider(provider);
        grid.addExpandListener(event -> { if (!changingExpansion) event.getItems().forEach(row -> expanded.add(row.id())); });
        grid.addCollapseListener(event -> { if (!changingExpansion) event.getItems().forEach(row -> expanded.remove(row.id())); });
        empty.setId("permission-object-empty");
        add(toolbar, empty, grid); setFlexShrink(0, toolbar, empty); setFlexGrow(1, grid);
        workspace.addSubjectListener(snapshot -> { pending = snapshot; if (active) applySnapshot(); });
        render();
    }

    private void buildHierarchy() {
        for (String id : List.of(PermissionAreas.COMMON, PermissionAreas.UNASSIGNED)) {
            rows.put(groupKey(id), new Row(groupKey(id), id.equals(PermissionAreas.COMMON) ? "Общие права" : "Без области", null));
            parents.put(groupKey(id), null); expanded.add(groupKey(id));
        }
        var entities = new HashMap<Class<?>, PermissionObjectRow>();
        catalog.rows().filter(row -> row.kind() == PermissionObjectRow.Kind.ENTITY).forEach(row -> entities.put(row.entityType(), row));
        catalog.groups().forEach(group -> {
            rows.put(groupKey(group.id()), new Row(groupKey(group.id()), group.title(), null));
            String parent = group.parentId() == null ? null : groupKey(group.parentId());
            if (parent == null && group.subsystemMarker() == null && !group.rows().isEmpty())
                parent = groupKey(group.common() ? PermissionAreas.COMMON : PermissionAreas.UNASSIGNED);
            parents.put(groupKey(group.id()), parent);
            expanded.add(groupKey(group.id()));
        });
        catalog.rows().forEach(row -> {
            String title = row.kind() == PermissionObjectRow.Kind.SETTINGS ? "Настройки Области" : row.title();
            if (row.kind() == PermissionObjectRow.Kind.API) {
                int separator = title.lastIndexOf(" — API ");
                if (separator >= 0) title = title.substring(separator + 3);
            }
            rows.put(row.id(), new Row(row.id(), title, row));
            var owner = row.kind() == PermissionObjectRow.Kind.API ? entities.get(row.entityType()) : null;
            parents.put(row.id(), owner == null ? groupKey(row.groupId()) : owner.id());
        });
        // Catalogue order is stable; keep actions and additional definitions after every other root.
        var groups = catalog.groups().stream().sorted(Comparator.comparingInt(group -> switch (group.id()) {
            case "aux:actions" -> 1; case "aux:technical" -> 2; default -> 0;
        })).toList();
        addChild(rows.get(groupKey(PermissionAreas.COMMON))); addChild(rows.get(groupKey(PermissionAreas.UNASSIGNED)));
        groups.forEach(group -> addChild(rows.get(groupKey(group.id()))));
        catalog.rows().forEach(row -> addChild(rows.get(row.id())));
    }
    private static String groupKey(String id) { return "group:" + id; }
    private void addChild(Row row) { children.computeIfAbsent(parents.get(row.id()), ignored -> new ArrayList<>()).add(row); }
    public void setScopeNavigation(Consumer<String> navigation) { scopeNavigation = Objects.requireNonNull(navigation); }
    public TreeGrid<Row> grid() { return grid; }
    public Row row(String id) { return Objects.requireNonNull(rows.get(id), "Unknown permission row"); }
    public Filter filter() { return filter; }
    public void filter(Filter value) {
        if (filter == Objects.requireNonNull(value)) return;
        filter = value; workspace.clearCellSelection(); render();
    }
    public void search(String term) { search.setValue(term); }
    public void setActive(boolean value) {
        boolean activating = value && !active; active = value;
        if (activating) { pending = workspace.active().orElse(null); applySnapshot(); }
    }
    public void render() { pending = workspace.active().orElse(null); if (active) applySnapshot(); }
    public List<PermissionObjectRow> visibleRows() {
        String term = search.getValue().strip().toLowerCase(Locale.ROOT);
        return catalog.rows().filter(this::inArea).filter(row -> row.title().toLowerCase(Locale.ROOT).contains(term)
            || rows.get(row.id()).title().toLowerCase(Locale.ROOT).contains(term)).filter(this::matchesFilter).toList();
    }
    private boolean changed(PermissionObjectRow row) {
        return row.columns().stream().map(PermissionObjectRow.Column::binding)
            .anyMatch(binding -> changedFlags.contains(new DraftFlag(binding.authority(), binding.key(), binding.flag())));
    }
    private boolean effective(PermissionObjectRow row) {
        return row.columns().stream().map(column -> states.get(column.binding())).filter(Objects::nonNull).anyMatch(PermissionCellState::effective);
    }
    private boolean matchesFilter(PermissionObjectRow row) {
        return pending != null && switch (filter) { case ALL -> true; case ACCESS -> effective(row); case CHANGED -> changed(row); };
    }
    private void applySnapshot() {
        var subject = pending == null ? null : pending.subject();
        boolean subjectChanged = !Objects.equals(subject, renderedSubject);
        renderedSubject = subject;
        var index = new LinkedHashMap<PermissionBinding, PermissionCellState>();
        if (pending != null) pending.cells().stream().filter(cell -> cell.address().valueId() == null).forEach(cell -> index.put(cell.binding(), cell));
        states = index;
        var changed = new HashSet<DraftFlag>();
        if (subject != null) workspace.drafts().patch(subject.identity()).ifPresent(patch -> patch.changes().stream()
            .filter(change -> change.address().valueId() == null).forEach(change -> change.desiredFlags().keySet()
                .forEach(flag -> changed.add(new DraftFlag(change.address().authority(), change.address().key(), flag)))));
        changedFlags = changed;
        if (subjectChanged) mounted.clear();
        else mounted.forEach((key, cells) -> {
            var object = rows.get(key.rowId()).object();
            var binding = object.columns().stream().filter(column -> column.binding().flag() == key.flag()).findFirst().orElseThrow().binding();
            var next = states.get(binding);
            if (next != null) cells.forEach(cell -> { if (!next.equals(cell.state())) cell.setState(next); });
        });
        var next = new LinkedHashSet<String>(); visibleRows().forEach(row -> next.add(row.id()));
        boolean compositionChanged = hierarchyChanged || !next.equals(matches);
        matches = next;
        if (compositionChanged) { rebuildTree(); hierarchyChanged = false; }
        else if (subjectChanged) provider.refreshAll();
        long changedRows = catalog.rows().filter(this::inArea).filter(this::changed).count();
        for (var value : Filter.values()) {
            var button = filters.get(value); button.setText(filterTitle(value) + (value == Filter.CHANGED ? " · " + changedRows : ""));
            button.getElement().setAttribute("aria-pressed", Boolean.toString(value == filter));
            if (value == filter) button.addThemeVariants(ButtonVariant.LUMO_PRIMARY); else button.removeThemeVariants(ButtonVariant.LUMO_PRIMARY);
        }
        empty.setVisible(matches.isEmpty());
    }
    private void rebuildTree() {
        var included = new LinkedHashSet<>(matches);
        for (String id : matches) {
            var visited = new HashSet<String>();
            for (String parent = parents.get(id); parent != null; parent = parents.get(parent)) {
                if (!visited.add(parent)) throw new IllegalStateException("Cyclic permission hierarchy");
                if (!areaAncestor(parent)) included.add(parent);
            }
        }
        tree.clear(); addChildren(null, null, included); applyExpansion(); provider.refreshAll();
    }
    private void addChildren(String parentId, Row parent, Set<String> included) {
        for (Row child : children.getOrDefault(parentId, List.of())) {
            if (included.contains(child.id())) { tree.addItem(parent, child); addChildren(child.id(), child, included); }
            else if (areaAncestor(child.id())) addChildren(child.id(), parent, included);
        }
    }
    private void applyExpansion() {
        changingExpansion = true;
        try {
            for (var row : rows.values()) if (tree.contains(row)) {
                if (expanded.contains(row.id())) grid.expand(row); else grid.collapse(row);
            }
        } finally { changingExpansion = false; }
    }
    private Component operation(Row row, PermissionBinding.Flag flag) {
        if (row.group() || !matches.contains(row.id())) return new Span();
        var column = row.object().columns().stream().filter(value -> value.binding().flag() == flag).findFirst().orElse(null);
        var context = new PermissionCell.Context(row.object().title(), column == null ? flagTitle(flag) : operationTitle(row.object(), column), null, null);
        if (column == null) return PermissionCell.unsupported(context);
        var state = Objects.requireNonNull(states.get(column.binding()), "Permission snapshot is missing a catalogue binding");
        var cell = workspace.permissionCell(context, pending.subject(), state, enabled -> {
            workspace.change(state.address(), flag, enabled); workspace.reloadActive();
            if (!matches.contains(row.id())) {
                workspace.clearCellSelection(); focusTable();
            }
        });
        var key = new CellKey(row.id(), flag);
        Runnable register = () -> {
            if (!cell.subject().equals(renderedSubject)) return;
            mounted.computeIfAbsent(key, ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(cell);
            var latest = states.get(column.binding()); if (latest != null && !latest.equals(cell.state())) cell.setState(latest);
        };
        register.run(); cell.addAttachListener(event -> register.run());
        cell.addDetachListener(event -> {
            var values = mounted.get(key); if (values == null) return;
            values.remove(cell); if (values.isEmpty()) mounted.remove(key);
        });
        return cell;
    }
    private Component scopeLinks(Row row) {
        if (row.group() || !matches.contains(row.id())) return new Span();
        var links = new HorizontalLayout(); links.setSpacing(false); links.addClassName("permission-scope-links");
        row.object().scopeIds().forEach(id -> {
            var link = new Button(catalog.scope(id).map(PermissionCatalog.Scope::title).orElse(id), event -> scopeNavigation.accept(id));
            link.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL); links.add(link);
        }); return links;
    }
    public Runnable captureContext() {
        String term = search.getValue(); Filter savedFilter = filter; var savedExpanded = new LinkedHashSet<>(expanded);
        return () -> {
            expanded.clear(); expanded.addAll(savedExpanded); filter = savedFilter; search.setValue(term); render();
            if (active) { applyExpansion(); focusTable(); }
        };
    }
    public void reveal(String key) {
        filter = Filter.ALL; search.clear();
        var target = catalog.rows().filter(row -> row.columns().stream().anyMatch(column -> column.binding().key().equals(key))).findFirst();
        target.ifPresent(row -> {
            for (String parent = parents.get(row.id()); parent != null; parent = parents.get(parent)) expanded.add(parent);
        });
        render(); applyExpansion();
        target.ifPresent(row -> grid.scrollToItem(rows.get(row.id())));
        focusTable();
    }
    private void focusTable() {
        // The removed body's checkbox cannot retain focus, and the grid host is not focusable.
        // A header cell survives provider updates and remains a normal keyboard entry into the tree.
        grid.getElement().executeJs("requestAnimationFrame(() => { this.shadowRoot?.querySelector('thead [role=\"columnheader\"]')?.focus({preventScroll:true}); });");
    }
    private static String operationTitle(PermissionObjectRow row, PermissionObjectRow.Column column) {
        if (row.kind() == PermissionObjectRow.Kind.SETTINGS && column.binding().flag() == PermissionBinding.Flag.UPDATE) return "Изменение настроек";
        var operations = column.binding().operations();
        if (operations.contains(C5Operation.CREATE) && operations.contains(C5Operation.UPDATE)) return "Создание и изменение";
        return column.title();
    }
    private static String flagTitle(PermissionBinding.Flag flag) {
        return switch (flag) { case READ -> "Чтение"; case UPDATE -> "Создание и изменение"; case DELETE -> "Удаление"; };
    }
    private static String filterTitle(Filter filter) {
        return switch (filter) { case ALL -> "Все"; case ACCESS -> "С доступом"; case CHANGED -> "Изменённые"; };
    }
}
