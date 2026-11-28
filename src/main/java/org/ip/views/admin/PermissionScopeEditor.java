package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import java.util.*;
import org.ip.application.access.*;
import org.ip.persistence.access.PermissionScopePageService;
import org.ipro.filtergrid.TextFilter;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.filtergrid.jpa.JpaFilterGrid;

/** Shared lazy editor instantiated with the registered source's actual JPA type. */
public class PermissionScopeEditor<T> extends VerticalLayout {
    private final PermissionWorkspace workspace;
    private final PermissionCatalog.Scope scope;
    private final JpaFilterGrid<T> grid;
    public enum Filter { ALL, ACCESS, CHANGED }
    private Filter filter = Filter.ALL;
    private final Map<Filter, Button> filters = new EnumMap<>(Filter.class);
    private final Map<PermissionGrantAddress, Set<PermissionCell>> mounted = new HashMap<>();
    private final HorizontalLayout position = new HorizontalLayout();
    private SubjectRef renderedSubject;
    private PermissionStateService.Snapshot globalSnapshot;
    private final Map<Long, List<PermissionCellState>> cells = new LinkedHashMap<>();
    private final VerticalLayout globals = new VerticalLayout();
    private final PermissionStateService states;
    private Long positionedId;
    public PermissionScopeEditor(PermissionWorkspace workspace, PermissionCatalog catalog, PermissionCatalog.Scope scope,
                                  Class<T> source, PermissionScopePageService pages, PermissionStateService states, Runnable back) {
        this.workspace = workspace; this.scope = scope;
        this.states = states;
        setSizeFull(); setPadding(false);
        addClassName("permission-scope-editor");
        var toolbar = new HorizontalLayout(new Button("Права на объекты", event -> back.run())); toolbar.setWrap(true);
        for (var value : Filter.values()) {
            var button = new Button(filterTitle(value), event -> filter(value));
            button.setId("permission-scope-filter-" + scope.id() + "-" + value.name().toLowerCase(Locale.ROOT));
            button.addThemeVariants(ButtonVariant.LUMO_SMALL); filters.put(value, button); toolbar.add(button);
        }
        position.add(new Span("Показана одна запись"), new Button("Показать все", event -> { positionedId = null; refresh(); }));
        position.setVisible(false); add(toolbar, position);
        var descriptionContent = new VerticalLayout(); descriptionContent.setPadding(false);
        var description = new Details("Описание", descriptionContent);
        description.addClassName("permission-scope-description"); description.setWidthFull();
        add(description);
        var sharedAreas = new PermissionAreas(catalog).areasFor(scope);
        if (sharedAreas.size() > 1) {
            var notice = new Span("Общее ограничение для Областей: " + String.join(", ", sharedAreas.stream().map(PermissionAreas.Area::title).toList())
                + ". Изменения действуют во всех этих Областях.");
            notice.addClassName("permission-workspace-notice"); descriptionContent.add(notice);
        }
        descriptionContent.add(new Span("Вид доступа «" + scope.title() + "». Используется: " + String.join(", ",
            scope.affectedObjectIds().stream().map(id -> catalog.row(id).map(PermissionObjectRow::title).orElse(id)).toList())));
        descriptionContent.add(new Span("Ограничение задаёт область данных, а не право редактировать справочник. Для накладной проверяются журнал и филиалы обеих сторон; также требуется право на объект."));
        descriptionContent.add(new Span("Глобальный доступ включает все записи, в том числе новые. Снятие отдельной галки не создаёт исключение."));
        globals.setPadding(false); add(globals);
        grid = new JpaFilterGrid<>(source, (spec, pageable) -> {
            var active = workspace.active().orElse(null);
            if (active == null) return org.springframework.data.domain.Page.empty(pageable);
            var result = pages.entitiesWithPatch(active.subject().identity(), scope.id(), source, spec, pageable, filter == Filter.ACCESS,
                workspace.drafts().scope(active.subject().identity(), scope.id()), workspace.drafts().patch(active.subject().identity()).orElse(null));
            result.permissions().cells().forEach(cell -> {
                if (!cells.containsKey(cell.address().valueId())) cells.put(cell.address().valueId(), new ArrayList<>());
                var row = cells.get(cell.address().valueId()); row.removeIf(previous -> previous.binding().equals(cell.binding())); row.add(cell);
            });
            while (cells.size() > 500) cells.remove(cells.keySet().iterator().next());
            return result.page();
        });
        grid.addColumnFilter("code", "Код", value -> text(value, "getCode"), new TextFilter<>());
        grid.addColumnFilter("name", "Наименование", value -> text(value, "getName"), new TextFilter<>());
        scope.columns().forEach(column -> grid.addComponentColumn(value -> {
            long id = ((Number) ((IdentifiableEntity<?>) value).getId()).longValue();
            var state = cells.getOrDefault(id, List.of()).stream().filter(cell -> cell.binding().equals(column.binding())).findFirst().orElse(null);
            if (state == null) return new Span("Состояние обновляется");
            String recordLabel = text(value, "getCode") + " · " + text(value, "getName");
            return createCell(new PermissionCell.Context(scope.title() + " · " + recordLabel, column.title(), scope.id(), recordLabel), state);
        }).setHeader(column.title()).setTextAlign(com.vaadin.flow.component.grid.ColumnTextAlign.CENTER));
        grid.build(); grid.setSizeFull(); add(grid); setFlexGrow(1, grid);
        grid.getGrid().getColumns().forEach(column -> column.setResizable(true));
        setFlexShrink(0, toolbar, position, description, globals);
    }
    private PermissionCell createCell(PermissionCell.Context context, PermissionCellState state) {
        var created = workspace.permissionCell(context, workspace.active().orElseThrow().subject(), state, enabled -> {
            var before = changedIds();
            workspace.change(state.address(), state.binding().flag(), enabled);
            updateMounted(); updateFilters();
            var row = cells.getOrDefault(state.address().valueId(), List.of());
            boolean removed = state.address().valueId() != null && ((filter == Filter.ACCESS && row.stream().noneMatch(PermissionCellState::effective))
                || (filter == Filter.CHANGED && !changedIds().contains(state.address().valueId())));
            if (state.address().valueId() == null || removed || (filter == Filter.CHANGED && !before.equals(changedIds()))) {
                updateSpecification(); grid.refreshAll();
                if (removed) { workspace.clearCellSelection(); focusTable(); }
            }
        });
        Runnable register = () -> {
            if (renderedSubject != null && !created.subject().equals(renderedSubject)) return;
            mounted.computeIfAbsent(state.address(), ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(created);
        };
        register.run(); created.addAttachListener(event -> register.run());
        created.addDetachListener(event -> { var values = mounted.get(state.address()); if (values != null) {
            values.remove(created); if (values.isEmpty()) mounted.remove(state.address());
        } });
        return created;
    }
    public void refresh() {
        var active = workspace.active().orElse(null); if (active == null) return;
        if (!Objects.equals(renderedSubject, active.subject())) { mounted.clear(); globals.removeAll(); globalSnapshot = null; }
        renderedSubject = active.subject();
        cells.clear(); renderGlobals(); updateFilters(); updateSpecification(); grid.refreshAll();
    }
    private void updateMounted() {
        var active = workspace.active().orElseThrow();
        var ids = mounted.keySet().stream().map(PermissionGrantAddress::valueId).filter(Objects::nonNull).distinct().toList();
        if (!ids.isEmpty()) {
            var snapshot = states.scopeWithPatch(active.subject().identity(), scope.id(), ids,
                workspace.drafts().scope(active.subject().identity(), scope.id()), workspace.drafts().patch(active.subject().identity()).orElse(null));
            snapshot.cells().forEach(state -> {
                var row = cells.computeIfAbsent(state.address().valueId(), ignored -> new ArrayList<>());
                row.removeIf(previous -> previous.binding().equals(state.binding())); row.add(state); apply(state);
            });
        }
        renderGlobals();
    }
    private void apply(PermissionCellState state) {
        mounted.getOrDefault(state.address(), Set.of()).stream().filter(cell -> cell.state().binding().equals(state.binding()))
            .forEach(cell -> { if (!state.equals(cell.state())) cell.setState(state); });
    }
    private void renderGlobals() {
        var active = workspace.active().orElseThrow();
        var snapshot = states.globalScope(active.subject().identity(), scope.id(), workspace.drafts().patch(active.subject().identity()).orElse(null));
        boolean hadAll = globalSnapshot != null && globalSnapshot.cells().stream().anyMatch(cell -> cell.binding().key().equals("*") && cell.effective());
        boolean hasAll = snapshot.cells().stream().anyMatch(cell -> cell.binding().key().equals("*") && cell.effective());
        if (globalSnapshot == null || hadAll != hasAll) {
            mounted.keySet().removeIf(address -> address.valueId() == null); globals.removeAll();
            for (String key : hasAll ? List.of(scope.id(), "*") : List.of(scope.id())) {
                String label = key.equals("*") ? "Полный доступ ко всем ограничениям записей" : "Для всех записей, включая новые";
                var line = new HorizontalLayout(new Span(label)); line.setWrap(true);
                line.setAlignItems(Alignment.CENTER); line.addClassName("permission-scope-global-line");
                snapshot.cells().stream().filter(state -> state.binding().key().equals(key)).forEach(state -> line.add(createCell(
                    new PermissionCell.Context(scope.title() + " · " + label, flagTitle(state.binding().flag()), scope.id(), null), state)));
                globals.add(line);
            }
        } else snapshot.cells().forEach(this::apply);
        globalSnapshot = snapshot;
    }
    private Set<Long> changedIds() {
        return workspace.active().map(active -> workspace.drafts().patch(active.subject().identity()).stream()
            .flatMap(patch -> patch.changes().stream()).filter(change -> change.address().authority() == PermissionBinding.Authority.RLS
                && change.address().key().equals(scope.id()) && change.address().valueId() != null)
            .map(change -> change.address().valueId()).collect(java.util.stream.Collectors.toSet())).orElse(Set.of());
    }
    private void updateFilters() {
        filters.forEach((value, button) -> {
            button.setText(filterTitle(value) + (value == Filter.CHANGED ? " · " + changedIds().size() : ""));
            button.getElement().setAttribute("aria-pressed", Boolean.toString(value == filter));
            if (value == filter) button.addThemeVariants(ButtonVariant.LUMO_PRIMARY); else button.removeThemeVariants(ButtonVariant.LUMO_PRIMARY);
        });
    }
    private void updateSpecification() {
        position.setVisible(positionedId != null);
        var ids = Set.copyOf(changedIds()); var positioned = positionedId; var current = filter;
        grid.setAdditionalSpecification(positioned == null && current != Filter.CHANGED ? null : (root, query, cb) -> {
            var predicate = positioned == null ? cb.conjunction() : cb.equal(root.get("id"), positioned);
            return current == Filter.CHANGED ? cb.and(predicate, ids.isEmpty() ? cb.disjunction() : root.get("id").in(ids)) : predicate;
        });
    }
    public void filter(Filter value) { if (filter != value) { filter = Objects.requireNonNull(value); workspace.clearCellSelection(); refresh(); } }
    public Filter filter() { return filter; }
    private static String filterTitle(Filter value) { return switch (value) { case ALL -> "Все"; case ACCESS -> "С доступом"; case CHANGED -> "Изменённые"; }; }
    private static String flagTitle(PermissionBinding.Flag flag) { return switch (flag) { case READ -> "Чтение"; case UPDATE -> "Создание и изменение"; case DELETE -> "Удаление"; }; }
    private void focusTable() {
        grid.getGrid().getElement().executeJs("requestAnimationFrame(() => { this.shadowRoot?.querySelector('thead [role=\"columnheader\"]')?.focus({preventScroll:true}); });");
    }
    public JpaFilterGrid<T> filterGrid() { return grid; }
    public void selectedOnly(boolean value) { filter(value ? Filter.ACCESS : Filter.ALL); }
    public void reveal(Long valueId) {
        positionedId = valueId;
        grid.setAdditionalSpecification(valueId == null ? null : (root, query, cb) -> cb.equal(root.get("id"), valueId));
        if (valueId != null) {
            grid.clearVisualFilter();
            for (String field : List.of("code", "name")) {
                var filter = grid.getColumnFilter(field);
                if (filter instanceof TextFilter<?> text) text.getTextField().clear();
            }
            filter = Filter.ALL;
            grid.setAdditionalSpecification((root, query, cb) -> cb.equal(root.get("id"), valueId));
        }
        refresh(); grid.getGrid().scrollToStart(); focusTable();
    }
    public Runnable captureContext() {
        TextFilter<T> code = grid.getColumnFilter("code"); TextFilter<T> name = grid.getColumnFilter("name");
        String savedCode = code.getTextField().getValue(), savedName = name.getTextField().getValue();
        Filter savedFilter = filter; Long savedId = positionedId;
        return () -> {
            positionedId = savedId;
            grid.setAdditionalSpecification(savedId == null ? null : (root, query, cb) -> cb.equal(root.get("id"), savedId));
            code.getTextField().setValue(savedCode); name.getTextField().setValue(savedName); filter = savedFilter; refresh();
            focusTable();
        };
    }
    private static String text(Object value, String getter) {
        try { return Objects.toString(value.getClass().getMethod(getter).invoke(value), ""); }
        catch (ReflectiveOperationException failure) { throw new IllegalArgumentException("Source must expose code/name", failure); }
    }
}
