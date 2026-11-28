package org.ip.application.access;

import org.ip.persistence.access.PermissionScopePageService;

import org.ip.views.admin.PermissionWorkspace;
import org.ip.views.admin.PermissionWorkspaceUpdates;
import org.ipro.form.coordinator.FormCoordinator;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

public class PermissionWorkspaceP5IT extends PermissionSubjectSupport {
    @Autowired PermissionStateService stateService;
    @Autowired PermissionPatchService patchService;
    @Autowired PermissionWorkspaceUpdates updates;
    @Autowired PermissionCatalogService catalogs;
    @Autowired PermissionScopePageService pages;

    private PermissionWorkspace workspace() {
        return workspace(coordinator(), stateService, patchService);
    }
    private FormCoordinator coordinator() {
        var coordinator = org.mockito.Mockito.mock(FormCoordinator.class);
        org.mockito.Mockito.doReturn(list(org.ip.model.User.class, user, "username")).when(coordinator).createListForm(org.ip.model.User.class);
        org.mockito.Mockito.doReturn(list(org.ip.model.Role.class, first, "name")).when(coordinator).createListForm(org.ip.model.Role.class);
        return coordinator;
    }
    private PermissionWorkspace workspace(FormCoordinator coordinator, PermissionStateService states, PermissionPatchService patches) {
        var administration = org.mockito.Mockito.mock(org.ip.service.AccessGrantAdminService.class);
        org.mockito.Mockito.when(administration.ungrantedDefinitions()).thenReturn(java.util.List.of());
        return new PermissionWorkspace(coordinator, states, patches, updates, catalogs, administration, pages);
    }
    private static java.util.stream.Stream<com.vaadin.flow.component.Component> descendants(com.vaadin.flow.component.Component component) {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(component), component.getChildren().flatMap(PermissionWorkspaceP5IT::descendants));
    }
    private static <T extends com.vaadin.flow.component.Component> T component(PermissionWorkspace workspace, String id, Class<T> type) {
        return descendants(workspace).filter(value -> value.getId().orElse("").equals(id)).map(type::cast).findFirst().orElseThrow();
    }
    private static com.vaadin.flow.component.button.Button button(PermissionWorkspace workspace, String id) {
        return component(workspace, id, com.vaadin.flow.component.button.Button.class);
    }
    private static org.ip.views.admin.PermissionObjectMatrix matrix(PermissionWorkspace workspace) {
        return workspace.content().getChildren().filter(org.ip.views.admin.PermissionObjectMatrix.class::isInstance)
            .map(org.ip.views.admin.PermissionObjectMatrix.class::cast).findFirst().orElseThrow();
    }
    private <T extends org.ipro.identity.IdentifiableEntity<Long>> org.ipro.form.builtin.ListForm<T, Long> list(Class<T> type, T item, String column) {
        var metadata = org.mockito.Mockito.mock(org.ipro.metadata.EntityMetadataInfo.class);
        org.mockito.Mockito.doReturn(type).when(metadata).getEntityClass();
        org.mockito.Mockito.when(metadata.getListColumnPaths()).thenReturn(java.util.List.of(org.ipro.metadata.ColumnPath.resolve(type, column)));
        return new org.ipro.form.builtin.ListForm<>(metadata, new org.ipro.filtergrid.inmemory.InMemoryFilterGrid<>(type, java.util.List.of(item)));
    }

    @Test void embedsStandardListsAndSelectionImmediatelyChangesSubject() {
        var workspace = workspace();
        assertThat(workspace.active()).isEmpty();
        workspace.userList().getGrid().select(user);
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(SubjectRef.of(user).identity());
        assertThat(workspace.active().orElseThrow().roles()).hasSize(2);
        workspace.roleList().refresh();
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(SubjectRef.of(user).identity());
        workspace.userList().getGrid().deselectAll();
        assertThat(workspace.active()).isEmpty();
        assertThat(workspace.userList().getFilterGrid()).isNotNull();
        assertThat(workspace.roleList().getFilterGrid()).isNotNull();
    }
    @Test void switchesSubjectsWithoutSavingAndCancelKeepsOtherDrafts() {
        var workspace = workspace();
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5,
            org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class), null);
        workspace.select(SubjectRef.of(user).identity());
        workspace.change(address, PermissionBinding.Flag.READ, true);
        workspace.select(SubjectRef.of(first).identity());
        workspace.change(address, PermissionBinding.Flag.READ, true);
        assertThat(workspace.drafts().dirtySubjects()).hasSize(2);
        workspace.cancelActive();
        assertThat(workspace.drafts().dirtySubjects()).containsExactly(SubjectRef.of(user).identity());
        workspace.select(SubjectRef.of(user).identity());
        assertThat(workspace.doSave()).isTrue();
        assertThat(workspace.isDirty()).isFalse();
        assertThat(patchService.baseline(SubjectRef.of(user), address)).hasSize(1);
    }

    @Test void objectMatrixSearchAndDraftRecalculationUseTheActiveSubject() {
        var workspace = workspace();
        workspace.select(SubjectRef.of(user).identity());
        var matrix = matrix(workspace);
        long count = new org.ip.views.admin.PermissionAreas(catalogs.catalog()).get(org.ip.views.admin.PermissionAreas.COMMON).rowIds().size();
        assertThat(matrix.visibleRows()).hasSize((int) count);
        matrix.search("no-such-permission-object"); assertThat(matrix.visibleRows()).isEmpty();
        matrix.search("");
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5,
            org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class), null);
        workspace.change(address, PermissionBinding.Flag.READ, true); workspace.reloadActive();
        assertThat(workspace.active().orElseThrow().cells()).anyMatch(cell -> cell.address().equals(address)
            && cell.binding().flag() == PermissionBinding.Flag.READ && cell.effective() && cell.dirty());
        assertThat(matrix.visibleRows()).hasSize((int) count);
        assertThat(patchService.baseline(SubjectRef.of(user), address)).isEmpty();
    }

    @Test void registeredScopeEditorUsesRealJpaFilterGridAndSharedDraft() {
        var workspace = workspace(); workspace.select(SubjectRef.of(user).identity());
        var catalog = catalogs.catalog(); var scope = catalog.scope("BRANCH").orElseThrow();
        var editor = new org.ip.views.admin.PermissionScopeEditor<>(workspace, catalog, scope,
            org.ip.model.Branch.class, pages, stateService, () -> { });
        editor.refresh(); editor.selectedOnly(true);
        var provider = editor.filterGrid().getGrid().getDataProvider();
        assertThat(provider).isNotNull();
        assertThat(workspace.isDirty()).isFalse();
    }

    @Test void roleSourceNavigationUsesStableIdAndReturnsToUserWithDraftAndMatrixFilter() {
        var workspace = workspace(); var identity = SubjectRef.of(user).identity(); workspace.select(identity);
        var matrix = matrix(workspace); matrix.search("Пользователи");
        var originalRows = matrix.visibleRows();
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5,
            org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class), null);
        workspace.change(address, PermissionBinding.Flag.READ, true);
        workspace.navigateRole(SubjectRef.of(first), address);
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(SubjectRef.of(first).identity());
        assertThat(workspace.roleList().getSelectedItem().getId()).isEqualTo(first.getId());
        assertThat(component(workspace, "permission-information", com.vaadin.flow.component.html.Span.class).getText())
            .contains("Открыта роль «" + first.getName() + "»", "Фильтры списка ролей сброшены");
        assertThat(component(workspace, "permission-error", com.vaadin.flow.component.html.Span.class).isVisible()).isFalse();
        assertThat(button(workspace, "permission-return").getText()).isEqualTo("← Вернуться к " + user.getUsername());
        assertThat(component(workspace, "permission-role-position", com.vaadin.flow.component.orderedlayout.HorizontalLayout.class).isVisible()).isTrue();
        assertThat(workspace.drafts().patch(identity)).isPresent();
        matrix.search("other-filter");
        workspace.returnFromRole();
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(identity);
        assertThat(matrix.visibleRows()).containsExactlyElementsOf(originalRows);
        assertThat(workspace.drafts().changeCount(identity)).isEqualTo(1);
    }

    @Test void shellStartsEmptyAndShowsSubjectTypeRoleChipsAndOnlyInstanceToolbarCommands() {
        var coordinator = coordinator(); var workspace = workspace(coordinator, stateService, patchService);
        assertThat(component(workspace, "permission-empty", com.vaadin.flow.component.orderedlayout.VerticalLayout.class).isVisible()).isTrue();
        assertThat(button(workspace, "permission-save").isVisible()).isFalse();
        assertThat(button(workspace, "permission-cancel").isVisible()).isFalse();
        assertThat(button(workspace, "permission-refresh").isEnabled()).isFalse();
        var split = descendants(workspace).filter(com.vaadin.flow.component.splitlayout.SplitLayout.class::isInstance)
            .map(com.vaadin.flow.component.splitlayout.SplitLayout.class::cast).findFirst().orElseThrow();
        assertThat(split.getSplitterPosition()).isEqualTo(22);
        assertThat(component(workspace, "permission-sources", com.vaadin.flow.component.orderedlayout.VerticalLayout.class).isVisible()).isFalse();
        workspace.userList().getGrid().select(user);
        assertThat(component(workspace, "permission-subject-title", com.vaadin.flow.component.html.H3.class).getText()).isEqualTo(user.getUsername());
        assertThat(component(workspace, "permission-subject-type", com.vaadin.flow.component.html.Span.class).getText()).isEqualTo("пользователь");
        var assigned = component(workspace, "permission-assigned-roles", com.vaadin.flow.component.orderedlayout.HorizontalLayout.class);
        assertThat(assigned.getParent().orElseThrow().getChildren().map(value -> value.getId().orElse("")))
            .contains("permission-subject-title", "permission-subject-type");
        assertThat(button(workspace, "permission-roles-toggle").getText()).isEqualTo("Роли · 2 ▾");
        assertThat(descendants(workspace).filter(value -> value.getId().orElse("").equals("permission-edit-roles"))).isEmpty();
        assertThat(button(workspace, "permission-role-navigate").isEnabled()).isFalse();
        // The platform defaults remain unchanged; the workspace applies its own instance layer.
        assertThat(org.ipro.form.builder.ListCommandLayout.platformDefaults().override(org.ipro.form.action.CrudAction.CREATE.id()).view())
            .isEqualTo(org.ipro.form.builder.ListCommandLayout.CommandView.ICON_AND_TEXT);
        for (var list : java.util.List.of(workspace.userList(), workspace.roleList())) {
            var buttons = descendants(list).filter(com.vaadin.flow.component.button.Button.class::isInstance)
                .map(com.vaadin.flow.component.button.Button.class::cast)
                .filter(value -> value.getElement().hasAttribute("data-cb-view")).toList();
            assertThat(buttons).extracting(value -> value.getElement().getAttribute("aria-label"))
                .containsExactly("Создать", "Изменить");
            assertThat(buttons).allMatch(value -> value.getText().isEmpty() && value.getIcon() != null);
        }
        @SuppressWarnings("unchecked")
        var roleList = (com.vaadin.flow.component.listbox.ListBox<SubjectRef>) component(workspace, "permission-roles-list", com.vaadin.flow.component.listbox.ListBox.class);
        roleList.setValue(SubjectRef.of(second));
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(SubjectRef.of(user).identity());
        button(workspace, "permission-role-navigate").click();
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(SubjectRef.of(second).identity());
        assertThat(assigned.isVisible()).isFalse();
        assertThat(component(workspace, "permission-subject-type", com.vaadin.flow.component.html.Span.class).getText()).isEqualTo("роль");
        button(workspace, "permission-all-roles").click();
        assertThat(component(workspace, "permission-role-position", com.vaadin.flow.component.orderedlayout.HorizontalLayout.class).isVisible()).isFalse();
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(SubjectRef.of(second).identity());
    }

    @SuppressWarnings("unchecked")
    @Test void catalogueDrivesTabsAndScopeLinksReuseTheEditorAndReturnContext() {
        var workspace = workspace(); workspace.select(SubjectRef.of(user).identity());
        var tabs = component(workspace, "permission-sections", com.vaadin.flow.component.tabs.Tabs.class);
        var expected = java.util.List.of("Объекты", "Доступ к записям", "Изменения прав");
        assertThat(tabs.getChildren().map(com.vaadin.flow.component.tabs.Tab.class::cast).map(com.vaadin.flow.component.tabs.Tab::getLabel))
            .containsExactlyElementsOf(expected);
        assertThat(descendants(workspace).filter(org.ip.views.admin.PermissionScopeEditor.class::isInstance)).isEmpty();
        var branch = catalogs.catalog().scope("BRANCH").orElseThrow();
        var tab = tabs.getChildren().map(com.vaadin.flow.component.tabs.Tab.class::cast)
            .filter(value -> value.getLabel().equals("Доступ к записям")).findFirst().orElseThrow();
        // Invoke the real lazy cell renderer, then follow its scope link.
        var grid = descendants(workspace.content()).filter(com.vaadin.flow.component.grid.Grid.class::isInstance)
            .map(com.vaadin.flow.component.grid.Grid.class::cast).findFirst().orElseThrow();
        var column = (com.vaadin.flow.component.grid.Grid.Column<?>) grid.getColumns().getLast();
        var renderer = (com.vaadin.flow.data.renderer.ComponentRenderer<com.vaadin.flow.component.Component, org.ip.views.admin.PermissionObjectMatrix.Row>) column.getRenderer();
        var row = catalogs.catalog().rows().filter(value -> value.scopeIds().contains(branch.id())).findFirst().orElseThrow();
        workspace.selectArea(new org.ip.views.admin.PermissionAreas(catalogs.catalog()).areaOf(row.id()).id());
        var links = renderer.createComponent(matrix(workspace).row(row.id()));
        descendants(links).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).filter(value -> value.getText().equals(branch.title())).findFirst().orElseThrow().click();
        assertThat(tabs.getSelectedTab()).isSameAs(tab);
        var editor = descendants(workspace).filter(org.ip.views.admin.PermissionScopeEditor.class::isInstance)
            .map(org.ip.views.admin.PermissionScopeEditor.class::cast).findFirst().orElseThrow();
        editor.selectedOnly(true); editor.reveal(7L);
        var address = new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", 7L);
        workspace.navigateRole(SubjectRef.of(first), address);
        assertThat(tabs.getSelectedTab()).isSameAs(tab);
        workspace.returnFromRole();
        assertThat(tabs.getSelectedTab()).isSameAs(tab);
        assertThat(descendants(workspace).filter(org.ip.views.admin.PermissionScopeEditor.class::isInstance)).containsExactly(editor);
        tabs.setSelectedIndex(0); tabs.setSelectedTab(tab);
        assertThat(descendants(workspace).filter(org.ip.views.admin.PermissionScopeEditor.class::isInstance)).containsExactly(editor);
    }

    @Test void saveControlsCountNormalizedFlagsAndDraftChipsSwitchSubjectsWithoutDiscarding() {
        var workspace = workspace(); var identity = SubjectRef.of(user).identity(); workspace.select(identity);
        var address = new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", null);
        workspace.change(address, PermissionBinding.Flag.UPDATE, true);
        assertThat(button(workspace, "permission-save").isVisible()).isTrue();
        assertThat(button(workspace, "permission-save").getText()).isEqualTo("Сохранить · 2");
        assertThat(button(workspace, "permission-cancel").isVisible()).isTrue();
        workspace.select(SubjectRef.of(first).identity());
        assertThat(button(workspace, "permission-save").isVisible()).isFalse();
        var draftChip = component(workspace, "permission-other-drafts", com.vaadin.flow.component.orderedlayout.HorizontalLayout.class)
            .getChildren().filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).findFirst().orElseThrow();
        draftChip.click();
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(identity);
        var original = workspace.drafts().patch(identity).orElseThrow();
        button(workspace, "permission-refresh").click();
        assertThat(workspace.drafts().patch(identity)).hasValue(original);
        button(workspace, "permission-cancel").click();
        assertThat(button(workspace, "permission-save").isVisible()).isFalse();
        assertThat(workspace.drafts().dirtySubjects()).isEmpty();
    }

    @Test void conflictKeepsBaselinesAndExplicitDiscardOnlyClearsTheActiveSubject() {
        var failing = org.mockito.Mockito.mock(PermissionPatchService.class);
        org.mockito.Mockito.when(failing.baseline(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(java.util.List.of());
        org.mockito.Mockito.when(failing.save(org.mockito.ArgumentMatchers.any())).thenThrow(new PermissionPatchService.Conflict(java.util.List.of()));
        var workspace = workspace(coordinator(), stateService, failing);
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5,
            org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class), null);
        var userId = SubjectRef.of(user).identity(); var roleId = SubjectRef.of(first).identity();
        workspace.select(roleId); workspace.change(address, PermissionBinding.Flag.READ, true);
        workspace.select(userId); workspace.change(address, PermissionBinding.Flag.READ, true);
        var original = workspace.drafts().patch(userId).orElseThrow();
        assertThat(workspace.doSave()).isFalse();
        assertThat(workspace.drafts().patch(userId)).hasValue(original);
        assertThat(component(workspace, "permission-error", com.vaadin.flow.component.html.Span.class).getText())
            .contains("Пакет прав не сохранён", "Черновик сохранён");
        assertThat(component(workspace, "permission-conflict-actions", com.vaadin.flow.component.orderedlayout.HorizontalLayout.class).isVisible()).isTrue();
        button(workspace, "permission-refresh").click();
        assertThat(workspace.drafts().patch(userId)).hasValue(original);
        button(workspace, "permission-conflict-discard").click();
        assertThat(workspace.drafts().dirtySubjects()).containsExactly(roleId);
        assertThat(workspace.active().orElseThrow().subject().identity()).isEqualTo(userId);
        assertThat(component(workspace, "permission-conflict-actions", com.vaadin.flow.component.orderedlayout.HorizontalLayout.class).isVisible()).isFalse();
    }

    @Test void unexpectedSaveErrorHidesInternalDetailsAndSuccessfulSaveLeavesOtherDrafts() {
        var failing = org.mockito.Mockito.mock(PermissionPatchService.class);
        org.mockito.Mockito.when(failing.baseline(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(java.util.List.of());
        org.mockito.Mockito.when(failing.save(org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException("secret SQL detail"));
        var workspace = workspace(coordinator(), stateService, failing);
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5,
            org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class), null);
        workspace.select(SubjectRef.of(first).identity()); workspace.change(address, PermissionBinding.Flag.READ, true);
        workspace.select(SubjectRef.of(user).identity()); workspace.change(address, PermissionBinding.Flag.READ, true);
        assertThat(workspace.doSave()).isFalse();
        assertThat(component(workspace, "permission-error", com.vaadin.flow.component.html.Span.class).getText())
            .contains("черновик оставлен").doesNotContain("secret", "SQL");
        org.mockito.Mockito.doReturn(new PermissionPatchService.Saved(SubjectRef.of(user), java.util.List.of(address)))
            .when(failing).save(org.mockito.ArgumentMatchers.any());
        // A successful active-subject save must not let the external Savable guard close other drafts.
        assertThat(workspace.doSave()).isFalse();
        assertThat(workspace.drafts().dirtySubjects()).containsExactly(SubjectRef.of(first).identity());
        assertThat(button(workspace, "permission-save").isVisible()).isFalse();
    }

    @Test void twentyAdditionalScopesUseSearchableListAndOnlyThreeTabs() {
        var original = catalogs.catalog(); var example = original.scopes().getFirst();
        var extra = new PermissionCatalog.Scope("EXTRA", "Дополнительное ограничение", example.valueType(),
            example.columns().stream().map(column -> new PermissionObjectRow.Column(column.title(),
                new PermissionBinding("EXTRA", PermissionBinding.Authority.RLS, column.binding().flag(), column.binding().operations()))).toList(),
            java.util.List.of());
        var scopes = new java.util.ArrayList<>(original.scopes()); scopes.add(extra);
        for (int i = 1; i < 20; i++) {
            String key = "EXTRA-" + i;
            scopes.add(new PermissionCatalog.Scope(key, "Ограничение " + i, example.valueType(),
                example.columns().stream().map(column -> new PermissionObjectRow.Column(column.title(),
                    new PermissionBinding(key, PermissionBinding.Authority.RLS, column.binding().flag(), column.binding().operations()))).toList(), java.util.List.of()));
        }
        var catalogue = org.mockito.Mockito.mock(PermissionCatalogService.class);
        org.mockito.Mockito.when(catalogue.catalog()).thenReturn(new PermissionCatalog(original.groups(), scopes, original.diagnostics()));
        var workspace = new PermissionWorkspace(coordinator(), stateService, patchService, updates, catalogue,
            org.mockito.Mockito.mock(org.ip.service.AccessGrantAdminService.class), pages);
        assertThat(component(workspace, "permission-sections", com.vaadin.flow.component.tabs.Tabs.class).getChildren()
            .map(com.vaadin.flow.component.tabs.Tab.class::cast).map(com.vaadin.flow.component.tabs.Tab::getLabel))
            .containsExactly("Объекты", "Доступ к записям", "Изменения прав");
        workspace.select(SubjectRef.of(user).identity());
        assertThat(descendants(workspace).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).map(com.vaadin.flow.component.button.Button::getText))
            .contains("Дополнительное ограничение");
        component(workspace, "permission-scope-search", com.vaadin.flow.component.textfield.TextField.class).setValue("Дополнительное");
        var browser = component(workspace, "permission-scope-browser", org.ip.views.admin.PermissionScopeBrowser.class);
        assertThat(descendants(browser).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).map(com.vaadin.flow.component.button.Button::getText)
            .filter(text -> text.startsWith("Ограничение "))).isEmpty();
        assertThat(descendants(browser).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).map(com.vaadin.flow.component.button.Button::getText)).contains("Дополнительное ограничение");
    }

    @Test void failedSubjectLoadShowsSafeErrorAndEmptyState() {
        var unavailable = org.mockito.Mockito.mock(PermissionStateService.class);
        org.mockito.Mockito.when(unavailable.objectsWithDraft(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
            .thenThrow(new IllegalStateException("secret SQL detail"));
        var workspace = workspace(coordinator(), unavailable, patchService);
        workspace.select(SubjectRef.of(user).identity());
        assertThat(workspace.active()).isEmpty();
        assertThat(component(workspace, "permission-empty", com.vaadin.flow.component.orderedlayout.VerticalLayout.class).isVisible()).isTrue();
        assertThat(component(workspace, "permission-error", com.vaadin.flow.component.html.Span.class).getText())
            .contains("Не удалось загрузить").doesNotContain("secret", "SQL");
        assertThat(button(workspace, "permission-save").isVisible()).isFalse();
    }
}
