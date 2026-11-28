package org.ip.application.access;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.listbox.ListBox;
import com.vaadin.flow.component.textfield.TextField;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.ip.views.admin.PermissionAreas;
import org.ip.views.admin.PermissionAssignedRoles;
import org.ipro.rls.AccessGrant;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PermissionUiRefinementsTest {
    private Stream<Component> descendants(Component root) {
        return Stream.concat(Stream.of(root), root.getChildren().flatMap(this::descendants));
    }
    private PermissionObjectRow row(String id, String group) {
        return new PermissionObjectRow(id, PermissionObjectRow.Kind.ACTION, id, null, group, 0, List.of(), List.of());
    }
    @Test void commonRightsRequireAnExplicitDeclarationAndAllAreasKeepUnassignedObjects() {
        var common = row("shared", "global"); var missing = row("missing", "unknown"); var warehouse = row("warehouse", "warehouse");
        var catalog = new PermissionCatalog(List.of(
            new PermissionCatalog.Group("global", "Общесистемные действия", null, null, 0, List.of(common), true),
            new PermissionCatalog.Group("unknown", "Не указана область", null, null, 1, List.of(missing)),
            new PermissionCatalog.Group("warehouse", "Склад", null, String.class, 2, List.of(warehouse))),
            List.of(new PermissionCatalog.Scope("SHARED", "Общее ограничение", String.class, List.of(), List.of(common.id(), warehouse.id()))), List.of());
        var areas = new PermissionAreas(catalog);
        assertThat(areas.get(PermissionAreas.COMMON).rowIds()).containsExactly(common.id());
        assertThat(areas.areaOf(missing.id()).id()).isEqualTo(PermissionAreas.UNASSIGNED);
        assertThat(areas.get(PermissionAreas.ALL).rowIds()).containsExactlyInAnyOrder(common.id(), missing.id(), warehouse.id());
        assertThat(areas.choices().getFirst().id()).isEqualTo(PermissionAreas.ALL);
        assertThat(areas.scopes(areas.get(PermissionAreas.ALL))).hasSize(1);
    }
    @Test void tenRolesUseOneButtonAndSelectionNeverNavigatesUntilTheExplicitCommand() {
        var visited = new AtomicReference<SubjectRef>(); var panel = new PermissionAssignedRoles(visited::set);
        var roles = java.util.stream.IntStream.rangeClosed(1, 10).mapToObj(i ->
            new SubjectRef(AccessGrant.SubjectType.ROLE, (long) i, "role-" + i, "Роль " + i)).toList();
        panel.roles(roles);
        var buttons = panel.getChildren().filter(Button.class::isInstance).map(Button.class::cast).toList();
        assertThat(buttons).singleElement().satisfies(button -> assertThat(button.getText()).isEqualTo("Роли · 10 ▾"));
        @SuppressWarnings("unchecked") var list = (ListBox<SubjectRef>) descendants(panel).filter(ListBox.class::isInstance).findFirst().orElseThrow();
        var search = descendants(panel).filter(TextField.class::isInstance).map(TextField.class::cast).findFirst().orElseThrow();
        var navigate = descendants(panel).filter(Button.class::isInstance).map(Button.class::cast)
            .filter(button -> button.getText().equals("Перейти к правам роли")).findFirst().orElseThrow();
        list.setValue(roles.getFirst()); assertThat(visited.get()).isNull();
        search.setValue("Роль 10"); assertThat(navigate.isEnabled()).isFalse();
        assertThat(list.getListDataView().getItems()).containsExactly(roles.getLast());
        list.setValue(roles.getLast()); assertThat(visited.get()).isNull(); navigate.click();
        assertThat(visited.get()).isEqualTo(roles.getLast());
    }
}
