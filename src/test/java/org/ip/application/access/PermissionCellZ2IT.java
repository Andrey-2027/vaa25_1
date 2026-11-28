package org.ip.application.access;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.renderer.ComponentRenderer;
import java.util.*;
import java.util.stream.Stream;
import org.ip.model.User;
import org.ip.model.Role;
import org.ip.model.Branch;
import org.ip.persistence.access.PermissionScopePageService;
import org.ip.views.admin.*;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.rls.AccessGrant;
import org.ipro.rls.c5.C5PermissionKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real provenance/drafts with the shared cell and nonmodal panel; no application database. */
public class PermissionCellZ2IT extends PermissionSubjectSupport {
    @Autowired PermissionCatalogService catalogs;
    @Autowired PermissionPatchService patches;
    @Autowired PermissionScopePageService pages;
    @Autowired PermissionWorkspaceUpdates updates;

    private PermissionWorkspace workspace() {
        var navigator = mock(FormNavigator.class);
        doReturn(list(User.class, user, "username")).when(navigator).createListForm(User.class);
        doReturn(list(Role.class, first, "name")).when(navigator).createListForm(Role.class);
        var administration = mock(org.ip.service.AccessGrantAdminService.class);
        when(administration.ungrantedDefinitions()).thenReturn(List.of());
        var workspace = new PermissionWorkspace(navigator, states, patches, updates, catalogs, administration, pages);
        workspace.select(SubjectRef.of(user).identity()); return workspace;
    }
    private <T extends org.ipro.identity.IdentifiableEntity<Long>> org.ipro.form.builtin.ListForm<T, Long> list(Class<T> type, T value, String column) {
        var metadata = mock(org.ipro.metadata.EntityMetadataInfo.class); doReturn(type).when(metadata).getEntityClass();
        when(metadata.getListColumnPaths()).thenReturn(List.of(org.ipro.metadata.ColumnPath.resolve(type, column)));
        return new org.ipro.form.builtin.ListForm<>(metadata, new org.ipro.filtergrid.inmemory.InMemoryFilterGrid<>(type, List.of(value)));
    }
    private static Stream<Component> descendants(Component root) {
        return Stream.concat(Stream.of(root), root.getChildren().flatMap(PermissionCellZ2IT::descendants));
    }
    private static Button button(Component root, String id) {
        return descendants(root).filter(value -> value.getId().orElse("").equals(id)).map(Button.class::cast).findFirst().orElseThrow();
    }
    private static PermissionSourcesPanel panel(PermissionWorkspace workspace) {
        return descendants(workspace).filter(PermissionSourcesPanel.class::isInstance).map(PermissionSourcesPanel.class::cast).findFirst().orElseThrow();
    }
    private static String text(Component component) {
        return descendants(component).map(value -> value.getElement().getText()).reduce("", (a, b) -> a + "\n" + b);
    }
    private PermissionCellState state(PermissionWorkspace workspace, PermissionBinding.Flag flag) {
        return workspace.active().orElseThrow().cells().stream().filter(value -> value.binding().key().equals(C5PermissionKeys.entity(User.class))
            && value.binding().flag() == flag).findFirst().orElseThrow();
    }
    private PermissionCell cell(PermissionWorkspace workspace, PermissionBinding.Flag flag) {
        var state = state(workspace, flag);
        return workspace.permissionCell(new PermissionCell.Context("Пользователи", flag.name(), null, null), workspace.active().orElseThrow().subject(), state,
            enabled -> { workspace.change(state.address(), flag, enabled); workspace.reloadActive(); });
    }
    private void grant(SubjectRef subject, String key, Long valueId, boolean read, boolean update) {
        var grant = new AccessGrant(); grant.setSubjectType(subject.type()); grant.setSubjectKey(subject.subjectKey());
        grant.setDimension(key); grant.setDimensionValueId(valueId); grant.setCanRead(read); grant.setCanUpdate(update);
        repository.saveAndFlush(grant);
    }

    @Test void setStateKeepsTheCheckboxAndDistinguishesDirectInheritedCombinedAndDirty() {
        var workspace = workspace(); var cell = cell(workspace, PermissionBinding.Flag.READ);
        var checkbox = cell.getChildren().filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow();
        assertThat(checkbox.getValue()).isFalse();
        assertThat(checkbox.getAriaLabel()).hasValueSatisfying(label -> assertThat(label).contains("Пользователи", "READ", "доступа нет"));
        assertThat(cell.getChildren()).hasSize(1);
        grant(SubjectRef.of(user), C5PermissionKeys.entity(User.class), null, true, false);
        workspace.reloadActive(); cell.setState(state(workspace, PermissionBinding.Flag.READ));
        assertThat(cell.hasClassName("permission-cell-direct")).isTrue();
        assertThat(cell.hasClassName("permission-cell-inherited")).isFalse();
        grant(SubjectRef.of(first), C5PermissionKeys.entity(User.class), null, true, false);
        workspace.reloadActive(); cell.setState(state(workspace, PermissionBinding.Flag.READ));
        assertThat(cell.hasClassName("permission-cell-inherited")).isTrue();
        assertThat(cell.description()).contains("лично и ролью");
        cell.activate();
        assertThat(cell.state().direct()).isFalse(); assertThat(cell.state().effective()).isTrue();
        assertThat(cell.hasClassName("permission-cell-only-inherited")).isTrue();
        assertThat(cell.hasClassName("permission-cell-dirty")).isTrue();
        assertThat(checkbox.getValue()).isTrue(); assertThat(checkbox.isEnabled()).isTrue();
        assertThat(cell.getChildren().findFirst().orElseThrow()).isSameAs(checkbox);
        assertThat(panel(workspace).isVisible()).isFalse();
        assertThat(patches.baseline(SubjectRef.of(user), cell.state().address())).hasSize(1);
        assertThat(workspace.doSave()).isTrue(); cell.setState(state(workspace, PermissionBinding.Flag.READ));
        assertThat(cell.hasClassName("permission-cell-dirty")).isFalse();
        assertThat(cell.hasClassName("permission-cell-only-inherited")).isTrue();
    }

    @Test void inheritedClickOnlyExplainsAndPanelDoesNotFollowFocusOrOrdinaryEdits() {
        String key = C5PermissionKeys.entity(User.class);
        grant(SubjectRef.of(first), key, null, true, true);
        grant(SubjectRef.of(second), key, null, true, false);
        grant(SubjectRef.of(first), key, null, true, true); // historical duplicate; one displayed role
        var workspace = workspace(); var read = cell(workspace, PermissionBinding.Flag.READ);
        var update = cell(workspace, PermissionBinding.Flag.UPDATE); var delete = cell(workspace, PermissionBinding.Flag.DELETE);
        read.select(); assertThat(panel(workspace).isVisible()).isFalse();
        button(workspace, "permission-sources-command").click();
        assertThat(panel(workspace).current()).isSameAs(read);
        assertThat(text(panel(workspace))).contains(first.getName(), second.getName());
        assertThat(descendants(panel(workspace)).filter(Button.class::isInstance).map(Button.class::cast)
            .filter(value -> value.getText().equals("Открыть роль"))).hasSize(2);
        update.select(); assertThat(panel(workspace).current()).isSameAs(read);
        update.activate();
        assertThat(workspace.isDirty()).isFalse(); assertThat(panel(workspace).current()).isSameAs(update);
        assertThat(text(panel(workspace))).contains(first.getName()).doesNotContain(second.getName());
        delete.activate();
        assertThat(workspace.drafts().changeCount(SubjectRef.of(user).identity())).isEqualTo(1);
        assertThat(panel(workspace).current().sameCell(update)).isTrue();
        button(workspace, "permission-sources-assign").click();
        assertThat(panel(workspace).current().state().direct()).isTrue();
        assertThat(text(panel(workspace))).contains("лично и ролью", "Личное назначение");
        button(workspace, "permission-sources-remove").click();
        assertThat(panel(workspace).current().state().direct()).isFalse();
        assertThat(panel(workspace).current().state().effective()).isTrue();
        assertThat(text(panel(workspace))).doesNotContain("Личное назначение");
        assertThat(workspace.drafts().changeCount(SubjectRef.of(user).identity())).isEqualTo(1); // only delete remains
        button(workspace, "permission-sources-close").click(); assertThat(panel(workspace).isVisible()).isFalse();
        read.select(); assertThat(panel(workspace).isVisible()).isFalse();
    }

    @SuppressWarnings("unchecked")
    @Test void scopeRendererSuppliesCodeAndNameAndPanelGroupsOnlyMatchingRoleAndGlobalSources() {
        em.createNativeQuery("insert into branch (code,name,version) values ('Z2-A','Первый филиал',0),('Z2-B','Второй филиал',0)").executeUpdate();
        var branch = em.createQuery("select b from Branch b where b.code='Z2-A'", Branch.class).getSingleResult();
        var other = em.createQuery("select b from Branch b where b.code='Z2-B'", Branch.class).getSingleResult();
        grant(SubjectRef.of(first), "BRANCH", branch.getId(), true, false);
        grant(SubjectRef.of(first), "*", null, true, false);
        grant(SubjectRef.of(second), "BRANCH", other.getId(), true, false);
        grant(SubjectRef.of(user), "BRANCH", null, true, false);
        var workspace = workspace(); var catalog = catalogs.catalog();
        var editor = new PermissionScopeEditor<>(workspace, catalog, catalog.scope("BRANCH").orElseThrow(), Branch.class, pages, states, () -> { });
        editor.refresh(); editor.filterGrid().getGrid().getDataProvider().fetch(new Query<>(0, 50, List.of(), null, null)).toList();
        var column = editor.filterGrid().getGrid().getColumns().stream()
            .filter(value -> value.getRenderer() instanceof ComponentRenderer).findFirst().orElseThrow();
        var renderer = (ComponentRenderer<Component, Branch>) column.getRenderer();
        var cell = (PermissionCell) renderer.createComponent(branch);
        assertThat(cell.context().recordLabel()).isEqualTo("Z2-A · Первый филиал");
        assertThat(cell.hasClassName("permission-cell-global")).isTrue();
        cell.activate();
        assertThat(workspace.isDirty()).isFalse();
        assertThat(text(panel(workspace))).contains("Z2-A", "Первый филиал", first.getName(), "Для всех записей", "Полный доступ", "Личное назначение")
            .doesNotContain(second.getName(), "Z2-B", "id=");
        assertThat(descendants(panel(workspace)).filter(Button.class::isInstance).map(Button.class::cast)
            .filter(value -> value.getText().equals("Открыть роль"))).hasSize(1);
        button(workspace, "permission-sources-assign").click();
        assertThat(panel(workspace).current().state().direct()).isTrue();
        button(workspace, "permission-sources-remove").click();
        assertThat(panel(workspace).current().state().direct()).isFalse();
        assertThat(panel(workspace).current().state().effective()).isTrue();
        assertThat(text(panel(workspace))).contains("Точечное снятие не создаёт исключения");
    }

    @Test void systemRuleIsInteractiveAndUnsupportedOperationHasNoCheckbox() {
        var workspace = workspace();
        var bootstrap = states.newScopeValue(SubjectRef.of(user).identity(), "BRANCH").cells().getFirst();
        var context = new PermissionCell.Context("Филиалы · новая запись", "Создание и изменение", "BRANCH", null);
        var cell = workspace.permissionCell(context, SubjectRef.of(user), bootstrap, enabled -> fail("Explaining a system rule must not edit the draft"));
        cell.activate();
        assertThat(cell.hasClassName("permission-cell-system")).isTrue();
        assertThat(cell.description()).contains("системным правилом");
        assertThat(text(panel(workspace))).contains("Системное правило", "Создание новой записи разрешено").doesNotContain("Bootstrap", "id=");
        var unsupported = PermissionCell.unsupported(context);
        assertThat(unsupported.getText()).isEqualTo("—");
        assertThat(descendants(unsupported).filter(Checkbox.class::isInstance)).isEmpty();
        assertThat(unsupported.getElement().getAttribute("aria-label")).contains(context.label(), "не поддерживается");
    }

    @Test void historicalValueScopedWildcardIsNotExplainedAsAccessToAllRecords() {
        grant(SubjectRef.of(first), "*", 71L, true, false);
        var workspace = workspace();
        var state = states.scope(SubjectRef.of(user).identity(), "BRANCH", List.of(71L)).cells().stream()
            .filter(value -> value.binding().flag() == PermissionBinding.Flag.READ).findFirst().orElseThrow();
        var cell = workspace.permissionCell(new PermissionCell.Context("Филиалы · Z2-H · Историческая запись", "Чтение", "BRANCH", "Z2-H · Историческая запись"),
            SubjectRef.of(user), state, enabled -> fail("Explanation must not edit permissions"));
        cell.activate();
        assertThat(cell.hasGlobalSource()).isFalse();
        assertThat(text(panel(workspace))).contains("Запись: Z2-H · Историческая запись").doesNotContain("Для всех записей", "Полный доступ", "id=");
    }

    @SuppressWarnings("unchecked")
    @Test void objectRendererUsesTheSharedCellAndSubjectSwitchClearsSourcesSelection() {
        var workspace = workspace();
        var grid = descendants(workspace.content()).filter(Grid.class::isInstance).map(Grid.class::cast).findFirst().orElseThrow();
        var column = (Grid.Column<?>) grid.getColumns().get(1);
        var renderer = (ComponentRenderer<Component, PermissionObjectMatrix.Row>) column.getRenderer();
        var row = catalogs.catalog().rows().filter(value -> value.entityType() == User.class).findFirst().orElseThrow();
        var matrix = descendants(workspace.content()).filter(PermissionObjectMatrix.class::isInstance).map(PermissionObjectMatrix.class::cast).findFirst().orElseThrow();
        var cell = (PermissionCell) renderer.createComponent(matrix.row(row.id()));
        assertThat(cell.context().object()).isEqualTo(row.title()); cell.select();
        button(workspace, "permission-sources-command").click(); assertThat(panel(workspace).isVisible()).isTrue();
        assertThat(text(panel(workspace))).contains("Доступа нет");
        workspace.select(SubjectRef.of(first).identity());
        assertThat(panel(workspace).isVisible()).isFalse();
        assertThat(button(workspace, "permission-sources-command").isEnabled()).isFalse();
        assertThat(descendants(panel(workspace)).filter(com.vaadin.flow.component.dialog.Dialog.class::isInstance)).isEmpty();
    }
}
