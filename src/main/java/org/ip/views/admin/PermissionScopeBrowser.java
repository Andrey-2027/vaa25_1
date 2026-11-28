package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.*;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import java.util.*;
import java.util.function.Function;
import org.ip.application.access.PermissionCatalog;

/** A bounded navigation list, independent of how many RLS dimensions are registered. */
public final class PermissionScopeBrowser extends HorizontalLayout {
    private final PermissionAreas areas;
    private final Function<PermissionCatalog.Scope, PermissionScopeEditor<?>> factory;
    private final VerticalLayout list = new VerticalLayout();
    private final VerticalLayout host = new VerticalLayout();
    private final TextField search = new TextField();
    private final Map<String, PermissionScopeEditor<?>> editors = new LinkedHashMap<>();
    private final Map<String, String> selectedByArea = new HashMap<>();
    private PermissionAreas.Area area;
    private String selected;
    private final Runnable clearSelection;
    public PermissionScopeBrowser(PermissionAreas areas, Function<PermissionCatalog.Scope, PermissionScopeEditor<?>> factory,
                                  Runnable clearSelection) {
        this.areas = areas; this.factory = factory; this.clearSelection = clearSelection;
        setSizeFull(); addClassName("permission-scope-browser"); setId("permission-scope-browser");
        search.setPlaceholder("Поиск по видам доступа…"); search.setAriaLabel("Поиск по видам доступа");
        search.setId("permission-scope-search"); search.setClearButtonVisible(true); search.setValueChangeMode(ValueChangeMode.LAZY);
        search.addValueChangeListener(event -> renderList());
        list.setPadding(false); list.addClassName("permission-scope-list");
        var navigation = new VerticalLayout(search, list); navigation.setPadding(false);
        navigation.setWidth("15em"); navigation.addClassName("permission-scope-navigation");
        host.setPadding(false); host.setSizeFull(); host.addClassName("permission-scope-host");
        add(navigation, host); setFlexGrow(1, host); setFlexShrink(0, navigation);
    }
    public void area(PermissionAreas.Area value) {
        if (Objects.equals(area, value)) return;
        area = value;
        var available = areas.scopes(area);
        String remembered = selectedByArea.get(area.id());
        selected = available.stream().filter(scope -> scope.id().equals(remembered)).findFirst()
            .or(() -> available.stream().findFirst()).map(PermissionCatalog.Scope::id).orElse(null);
        renderList();
        // Editors remain lazy until the tab is opened.
    }
    private void renderList() {
        list.removeAll(); if (area == null) return;
        var term = search.getValue().strip().toLowerCase(Locale.ROOT);
        var visible = areas.scopes(area).stream().filter(scope -> scope.title().toLowerCase(Locale.ROOT).contains(term)).toList();
        for (var scope : visible) {
            var button = new Button(scope.title(), event -> open(scope.id()));
            button.setWidthFull(); button.getElement().setAttribute("aria-pressed", Boolean.toString(scope.id().equals(selected)));
            list.add(button);
        }
        if (visible.isEmpty()) list.add(new Span(term.isEmpty() ? "В этой Области нет видов доступа к записям" : "Виды доступа не найдены"));
    }
    public void open(String id) {
        if (areas.scopes(area).stream().noneMatch(scope -> scope.id().equals(id))) throw new IllegalArgumentException("Scope outside area");
        selected = id; selectedByArea.put(area.id(), id); clearSelection.run(); renderList(); refresh();
    }
    public void refresh() {
        editors.values().forEach(editor -> editor.setVisible(false));
        if (selected == null) {
            host.getChildren().filter(Span.class::isInstance).toList().forEach(host::remove);
            host.add(new Span("В этой Области нет ограничений записей")); return;
        }
        host.getChildren().filter(Span.class::isInstance).toList().forEach(host::remove);
        var scope = areas.scopes(area).stream().filter(value -> value.id().equals(selected)).findFirst().orElseThrow();
        var editor = editors.computeIfAbsent(selected, id -> { var created = factory.apply(scope); host.add(created); return created; });
        editor.setVisible(true); editor.refresh();
    }
    public PermissionScopeEditor<?> current() { return editors.get(selected); }
    public String selected() { return selected; }
    public Runnable captureContext() {
        String saved = selected, term = search.getValue();
        var restore = current() == null ? (Runnable) () -> { } : current().captureContext();
        return () -> { search.setValue(term); if (saved != null) { open(saved); restore.run(); } };
    }
}
