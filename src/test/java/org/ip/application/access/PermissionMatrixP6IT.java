package org.ip.application.access;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.*;

public class PermissionMatrixP6IT extends PermissionSubjectSupport {
    @Autowired PermissionPatchService patches;
    @Autowired PermissionCatalogService catalogs;
    @Autowired org.ip.persistence.access.PermissionScopePageService pages;
    @Autowired org.ip.views.admin.PermissionWorkspaceUpdates updates;

    private org.ip.views.admin.PermissionWorkspace workspace(PermissionCatalog catalog) {
        var navigator = org.mockito.Mockito.mock(org.ipro.form.coordinator.FormNavigator.class);
        org.mockito.Mockito.doReturn(list(org.ip.model.User.class, user, "username")).when(navigator).createListForm(org.ip.model.User.class);
        org.mockito.Mockito.doReturn(list(org.ip.model.Role.class, first, "name")).when(navigator).createListForm(org.ip.model.Role.class);
        var service = org.mockito.Mockito.mock(PermissionCatalogService.class);
        org.mockito.Mockito.when(service.catalog()).thenReturn(catalog);
        var administration = org.mockito.Mockito.mock(org.ip.service.AccessGrantAdminService.class);
        org.mockito.Mockito.when(administration.ungrantedDefinitions()).thenReturn(java.util.List.of());
        var workspace = new org.ip.views.admin.PermissionWorkspace(navigator, states, patches, updates, service, administration, pages);
        workspace.select(SubjectRef.of(user).identity()); return workspace;
    }
    private <T extends org.ipro.identity.IdentifiableEntity<Long>> org.ipro.form.builtin.ListForm<T, Long> list(Class<T> type, T value, String column) {
        var metadata = org.mockito.Mockito.mock(org.ipro.metadata.EntityMetadataInfo.class);
        org.mockito.Mockito.doReturn(type).when(metadata).getEntityClass();
        org.mockito.Mockito.when(metadata.getListColumnPaths()).thenReturn(java.util.List.of(org.ipro.metadata.ColumnPath.resolve(type, column)));
        return new org.ipro.form.builtin.ListForm<>(metadata, new org.ipro.filtergrid.inmemory.InMemoryFilterGrid<>(type, java.util.List.of(value)));
    }
    private static org.ip.views.admin.PermissionObjectMatrix matrix(org.ip.views.admin.PermissionWorkspace workspace) {
        return workspace.content().getChildren().filter(org.ip.views.admin.PermissionObjectMatrix.class::isInstance)
            .map(org.ip.views.admin.PermissionObjectMatrix.class::cast).findFirst().orElseThrow();
    }
    @SuppressWarnings("unchecked")
    private static com.vaadin.flow.component.Component render(org.ip.views.admin.PermissionObjectMatrix matrix, String rowId, PermissionBinding.Flag flag) {
        var renderer = (com.vaadin.flow.data.renderer.ComponentRenderer<com.vaadin.flow.component.Component, org.ip.views.admin.PermissionObjectMatrix.Row>)
            matrix.grid().getColumnByKey(flag.name()).getRenderer();
        return renderer.createComponent(matrix.row(rowId));
    }
    private static java.util.stream.Stream<com.vaadin.flow.component.Component> descendants(com.vaadin.flow.component.Component root) {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(root), root.getChildren().flatMap(PermissionMatrixP6IT::descendants));
    }
    private void grant(String key) {
        var grant = new org.ipro.rls.AccessGrant(); grant.setSubjectType(org.ipro.rls.AccessGrant.SubjectType.USER);
        grant.setSubjectKey(user.getUsername()); grant.setDimension(key); grant.setCanRead(true); repository.saveAndFlush(grant);
    }

    @Test void ordinaryChangeKeepsGridProviderAndEveryRenderedCellAndMatchesTheServerSnapshot() {
        var catalog = catalogs.catalog(); var workspace = workspace(catalog); var matrix = matrix(workspace);
        var grid = matrix.grid(); var provider = grid.getDataProvider();
        var cells = new java.util.ArrayList<org.ip.views.admin.PermissionCell>();
        matrix.visibleRows().forEach(row -> row.columns().forEach(column -> cells.add(
            (org.ip.views.admin.PermissionCell) render(matrix, row.id(), column.binding().flag()))));
        var row = catalog.rows().filter(value -> value.entityType() == org.ip.model.User.class && value.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        matrix.grid().select(matrix.row(row.id()));
        assertThat(matrix.grid().asSingleSelect().getValue()).isEqualTo(matrix.row(row.id()));
        assertThat(workspace.isDirty()).isFalse();
        assertThat(matrix.grid().getColumns()).allMatch(com.vaadin.flow.component.grid.Grid.Column::isResizable);
        var selected = cells.stream().filter(cell -> cell.context().object().equals(row.title()) && cell.state().binding().flag() == PermissionBinding.Flag.READ).findFirst().orElseThrow();
        var checkbox = selected.getChildren().findFirst().orElseThrow();
        var events = new java.util.concurrent.atomic.AtomicInteger(); provider.addDataProviderListener(event -> events.incrementAndGet());
        selected.activate();
        assertThat(matrix.grid()).isSameAs(grid); assertThat(grid.getDataProvider()).isSameAs(provider);
        assertThat(events.get()).isZero(); assertThat(selected.getChildren().findFirst().orElseThrow()).isSameAs(checkbox);
        assertThat(selected.state().direct()).isTrue();
        for (var cell : cells) assertThat(cell.state()).isEqualTo(workspace.active().orElseThrow().cells().stream()
            .filter(value -> value.binding().equals(cell.state().binding()) && value.address().equals(cell.state().address())).findFirst().orElseThrow());
        assertThat(descendants(matrix).filter(com.vaadin.flow.component.grid.Grid.class::isInstance)).containsExactly(grid);
    }

    @Test void changedFilterContainsOnlyDraftRowsAndAccessRemovalImmediatelyUsesTheSameTreeForFetchAndCount() {
        String key = org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class); grant(key);
        var catalog = catalogs.catalog(); var workspace = workspace(catalog); var matrix = matrix(workspace);
        var row = catalog.rows().filter(value -> value.entityType() == org.ip.model.User.class && value.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        matrix.filter(org.ip.views.admin.PermissionObjectMatrix.Filter.ACCESS);
        assertThat(matrix.visibleRows()).extracting(PermissionObjectRow::id).contains(row.id());
        var cell = (org.ip.views.admin.PermissionCell) render(matrix, row.id(), PermissionBinding.Flag.READ);
        var provider = matrix.grid().getDataProvider(); cell.activate();
        assertThat(matrix.visibleRows()).extracting(PermissionObjectRow::id).doesNotContain(row.id());
        assertThat(matrix.grid().getTreeData().contains(matrix.row(row.id()))).isFalse();
        assertThat(provider.getChildCount(new com.vaadin.flow.data.provider.hierarchy.HierarchicalQuery<>(null, null)))
            .isEqualTo(matrix.grid().getTreeData().getRootItems().size());
        matrix.filter(org.ip.views.admin.PermissionObjectMatrix.Filter.CHANGED);
        assertThat(matrix.visibleRows()).extracting(PermissionObjectRow::id).containsExactly(row.id());
        cell = (org.ip.views.admin.PermissionCell) render(matrix, row.id(), PermissionBinding.Flag.READ); cell.activate();
        assertThat(matrix.visibleRows()).isEmpty();
        assertThat(matrix.grid().getTreeData().getRootItems()).isEmpty();
        assertThat(workspace.drafts().dirtySubjects()).isEmpty();
    }

    @Test void apiNestsUnderItsObjectAndUnchangedAncestorsAreContextOnlyWithNoGroupCheckboxes() {
        var real = catalogs.catalog();
        var userColumns = real.rows().filter(row -> row.entityType() == org.ip.model.User.class).findFirst().orElseThrow().columns();
        var roleRead = real.rows().filter(row -> row.entityType() == org.ip.model.Role.class).findFirst().orElseThrow().columns().getFirst();
        var owner = new PermissionObjectRow("user", PermissionObjectRow.Kind.ENTITY, "Пользователи", org.ip.model.User.class, "child", 0, userColumns, java.util.List.of());
        var api = new PermissionObjectRow("api", PermissionObjectRow.Kind.API, "Пользователи — API v1: список", org.ip.model.User.class, "child", 1, java.util.List.of(roleRead), java.util.List.of());
        var settings = new PermissionObjectRow("settings", PermissionObjectRow.Kind.SETTINGS, "Настройки — Производство", null, "child", 2, java.util.List.of(userColumns.get(1)), java.util.List.of());
        var action = new PermissionObjectRow("action", PermissionObjectRow.Kind.ACTION, "Действие", null, "aux:actions", 0, java.util.List.of(userColumns.get(1)), java.util.List.of());
        var technical = new PermissionObjectRow("technical", PermissionObjectRow.Kind.TECHNICAL, "Определение", null, "aux:technical", 0, java.util.List.of(userColumns.getFirst()), java.util.List.of());
        var catalog = new PermissionCatalog(java.util.List.of(
            new PermissionCatalog.Group("aux:technical", "Дополнительные определения", null, null, 0, java.util.List.of(technical)),
            new PermissionCatalog.Group("root", "Документы", null, null, 0, java.util.List.of()),
            new PermissionCatalog.Group("child", "Производство", "root", null, 0, java.util.List.of(owner, api, settings)),
            new PermissionCatalog.Group("empty", "Пустая область", null, null, 0, java.util.List.of()),
            new PermissionCatalog.Group("aux:actions", "Действия", null, null, 0, java.util.List.of(action), true)), java.util.List.of(), java.util.List.of());
        var workspace = workspace(catalog); workspace.selectArea(org.ip.views.admin.PermissionAreas.ALL);
        var matrix = matrix(workspace); var tree = matrix.grid().getTreeData();
        assertThat(tree.getParent(matrix.row("api"))).isSameAs(matrix.row("user"));
        assertThat(matrix.row("api").title()).isEqualTo("API v1: список");
        assertThat(matrix.row("settings").title()).isEqualTo("Настройки Области");
        assertThat(tree.getRootItems()).extracting(org.ip.views.admin.PermissionObjectMatrix.Row::title)
            .containsExactly("Общие права", "Без области", "Документы");
        assertThat(descendants(render(matrix, "group:root", PermissionBinding.Flag.READ)).filter(com.vaadin.flow.component.checkbox.Checkbox.class::isInstance)).isEmpty();
        grant(roleRead.binding().key()); workspace.reloadActive(); matrix.filter(org.ip.views.admin.PermissionObjectMatrix.Filter.ACCESS);
        assertThat(matrix.visibleRows()).extracting(PermissionObjectRow::id).containsExactly("api");
        assertThat(tree.contains(matrix.row("user"))).isTrue();
        assertThat(render(matrix, "user", PermissionBinding.Flag.READ)).isNotInstanceOf(org.ip.views.admin.PermissionCell.class);
        assertThat(render(matrix, "api", PermissionBinding.Flag.READ)).isInstanceOf(org.ip.views.admin.PermissionCell.class);
    }

    @Test void searchAndExpansionSurviveSubjectsAndInactiveObjectTabDoesNotRefreshCells() {
        var catalog = catalogs.catalog(); var workspace = workspace(catalog); var matrix = matrix(workspace);
        var row = catalog.rows().filter(value -> value.entityType() == org.ip.model.User.class && value.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        matrix.search(row.title()); var root = matrix.grid().getTreeData().getRootItems().getFirst(); matrix.grid().collapse(root);
        workspace.select(SubjectRef.of(first).identity());
        assertThat(matrix.grid().isExpanded(root)).isFalse();
        assertThat(matrix.visibleRows()).allMatch(value -> value.title().contains(row.title()));
        workspace.select(SubjectRef.of(user).identity()); matrix.grid().expand(root);
        var cell = (org.ip.views.admin.PermissionCell) render(matrix, row.id(), PermissionBinding.Flag.READ);
        var tabs = descendants(workspace).filter(component -> component.getId().orElse("").equals("permission-sections"))
            .map(com.vaadin.flow.component.tabs.Tabs.class::cast).findFirst().orElseThrow();
        var scopeTab = tabs.getChildren().map(com.vaadin.flow.component.tabs.Tab.class::cast)
            .filter(tab -> tab.getLabel().equals("Доступ к записям")).findFirst().orElseThrow();
        tabs.setSelectedTab(scopeTab);
        var events = new java.util.concurrent.atomic.AtomicInteger(); matrix.grid().getDataProvider().addDataProviderListener(event -> events.incrementAndGet());
        var before = cell.state(); workspace.change(before.address(), PermissionBinding.Flag.READ, true); workspace.reloadActive();
        assertThat(cell.state()).isEqualTo(before); assertThat(events.get()).isZero();
        tabs.setSelectedIndex(0);
        assertThat(cell.state().direct()).isTrue(); assertThat(events.get()).isZero();
        assertThat(matrix.grid().isExpanded(root)).isTrue();
    }

    @Test void sqlForAnEditDoesNotGrowWithTheNumberOfVisualRows() {
        var catalog = catalogs.catalog(); var userRow = catalog.rows().filter(row -> row.entityType() == org.ip.model.User.class).findFirst().orElseThrow();
        var groups = new java.util.ArrayList<>(catalog.groups());
        var aliases = new java.util.ArrayList<PermissionObjectRow>();
        for (int i = 0; i < 600; i++) aliases.add(new PermissionObjectRow("alias-" + i, PermissionObjectRow.Kind.TECHNICAL,
            "Представление " + i, null, "large", i, userRow.columns(), java.util.List.of()));
        groups.add(new PermissionCatalog.Group("large", "Большая область", null, null, 0, aliases, true));
        var small = workspace(catalog); var large = workspace(new PermissionCatalog(groups, catalog.scopes(), catalog.diagnostics()));
        var smallCell = (org.ip.views.admin.PermissionCell) render(matrix(small), userRow.id(), PermissionBinding.Flag.READ);
        var largeCell = (org.ip.views.admin.PermissionCell) render(matrix(large), userRow.id(), PermissionBinding.Flag.READ);
        var statistics = em.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled(); statistics.setStatisticsEnabled(true);
        try {
            small.reloadActive(); large.reloadActive(); statistics.clear(); smallCell.activate(); long normal = statistics.getPrepareStatementCount();
            statistics.clear(); largeCell.activate(); long expanded = statistics.getPrepareStatementCount();
            assertThat(normal).isPositive(); assertThat(expanded).isLessThanOrEqualTo(normal);
            assertThat(matrix(large).visibleRows()).hasSize(new org.ip.views.admin.PermissionAreas(catalog).get(org.ip.views.admin.PermissionAreas.COMMON).rowIds().size() + 600);
        } finally { statistics.setStatisticsEnabled(enabled); }
    }

    @Test void objectDraftOverlayKeepsRolesAndSeparatesReadFromCreateAndDeletePrerequisite() {
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5,
            org.ipro.rls.c5.C5PermissionKeys.entity(org.ip.model.User.class), null);
        var store = new PermissionDraftStore(); var subject = SubjectRef.of(user);
        store.change(subject, address, PermissionBinding.Flag.UPDATE, true, patches.baseline(subject, address));
        var snapshot = states.objectsWithDraft(subject.identity(), store.patch(subject.identity()).orElseThrow());
        var update = snapshot.cells().stream().filter(cell -> cell.address().equals(address) && cell.binding().flag() == PermissionBinding.Flag.UPDATE).findFirst().orElseThrow();
        assertThat(update.effective()).isTrue(); assertThat(update.dirty()).isTrue();
        assertThat(update.explanation()).contains("требует также чтения");
        assertThat(update.sources()).allMatch(source -> source.kind() == PermissionContribution.Kind.DRAFT_GRANT);
        assertThat(snapshot.cells()).anyMatch(cell -> cell.address().equals(address) && cell.binding().flag() == PermissionBinding.Flag.READ && !cell.effective());
        assertThat(patches.baseline(subject, address)).isEmpty();
        assertThat(catalogs.catalog().rows().filter(row -> row.entityType() == org.ip.model.User.class).findFirst().orElseThrow().columns()).hasSize(3);
    }

    @Test void areasKeepEveryRowAndShareScopeStateWithoutRepeatingAreaAncestors() {
        var original = catalogs.catalog();
        var userRow = original.rows().filter(row -> row.entityType() == org.ip.model.User.class && row.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        var roleRow = original.rows().filter(row -> row.entityType() == org.ip.model.Role.class && row.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        var a = new PermissionObjectRow("area-a-user", userRow.kind(), userRow.title(), userRow.entityType(), "a", 0, userRow.columns(), java.util.List.of("BRANCH"));
        var b = new PermissionObjectRow("area-b-role", roleRow.kind(), roleRow.title(), roleRow.entityType(), "b", 0, roleRow.columns(), java.util.List.of("BRANCH"));
        var common = new PermissionObjectRow("common-action", PermissionObjectRow.Kind.ACTION, "Общее действие", null, "aux:actions", 0, userRow.columns(), java.util.List.of());
        var scope = original.scope("BRANCH").orElseThrow();
        var catalog = new PermissionCatalog(java.util.List.of(
            new PermissionCatalog.Group("root", "Категория", null, null, 0, java.util.List.of()),
            new PermissionCatalog.Group("a", "Склад", "root", String.class, 0, java.util.List.of(a)),
            new PermissionCatalog.Group("b", "Продажи", "root", Integer.class, 1, java.util.List.of(b)),
            new PermissionCatalog.Group("aux:actions", "Действия", null, null, 0, java.util.List.of(common), true)),
            java.util.List.of(new PermissionCatalog.Scope(scope.id(), scope.title(), scope.valueType(), scope.columns(), java.util.List.of(a.id(), b.id()))), java.util.List.of());
        var areas = new org.ip.views.admin.PermissionAreas(catalog);
        assertThat(areas.all()).extracting(org.ip.views.admin.PermissionAreas.Area::id).containsExactly("common", "a", "b");
        assertThat(areas.all().stream().flatMap(area -> area.rowIds().stream())).containsExactlyInAnyOrder(a.id(), b.id(), common.id());
        assertThat(areas.areasFor(catalog.scopes().getFirst())).extracting(org.ip.views.admin.PermissionAreas.Area::title).containsExactly("Склад", "Продажи");
        var workspace = workspace(catalog); var matrix = matrix(workspace);
        assertThat(matrix.visibleRows()).containsExactly(common);
        workspace.selectArea("a");
        assertThat(matrix.visibleRows()).containsExactly(a);
        assertThat(matrix.grid().getTreeData().getRootItems()).extracting(org.ip.views.admin.PermissionObjectMatrix.Row::id).containsExactly(a.id());
        matrix.search("Пользователи"); matrix.filter(org.ip.views.admin.PermissionObjectMatrix.Filter.CHANGED);
        workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.C5, userRow.columns().getFirst().binding().key(), null), PermissionBinding.Flag.READ, true);
        workspace.selectArea("b"); assertThat(matrix.visibleRows()).containsExactly(b);
        workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.C5, roleRow.columns().getFirst().binding().key(), null), PermissionBinding.Flag.READ, true);
        workspace.selectArea("a");
        assertThat(matrix.filter()).isEqualTo(org.ip.views.admin.PermissionObjectMatrix.Filter.CHANGED);
        assertThat(matrix.visibleRows()).containsExactly(a); assertThat(workspace.drafts().changeCount(SubjectRef.of(user).identity())).isEqualTo(2);
        workspace.openScope("BRANCH", null);
        var firstEditor = descendants(workspace).filter(org.ip.views.admin.PermissionScopeEditor.class::isInstance).findFirst().orElseThrow();
        assertThat(descendants(firstEditor).filter(com.vaadin.flow.component.html.Span.class::isInstance)
            .map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText))
            .anyMatch(text -> text.contains("Склад, Продажи") && text.contains("во всех этих Областях"));
        var globalRead = descendants(firstEditor).filter(org.ip.views.admin.PermissionCell.class::isInstance)
            .map(org.ip.views.admin.PermissionCell.class::cast).filter(cell -> cell.state().binding().flag() == PermissionBinding.Flag.READ).findFirst().orElseThrow();
        globalRead.activate();
        var hiddenRefreshes = new java.util.concurrent.atomic.AtomicInteger();
        matrix.grid().getDataProvider().addDataProviderListener(event -> hiddenRefreshes.incrementAndGet());
        workspace.selectArea("b"); workspace.openScope("BRANCH", null);
        assertThat(hiddenRefreshes.get()).isZero();
        assertThat(descendants(workspace).filter(org.ip.views.admin.PermissionScopeEditor.class::isInstance)).containsExactly(firstEditor);
        assertThat(descendants(firstEditor).filter(org.ip.views.admin.PermissionCell.class::isInstance)
            .map(org.ip.views.admin.PermissionCell.class::cast).filter(cell -> cell.state().binding().flag() == PermissionBinding.Flag.READ))
            .allMatch(cell -> cell.state().direct() && cell.state().dirty());
        assertThat(workspace.doSave()).isTrue(); assertThat(workspace.isDirty()).isFalse();
        workspace.selectArea(org.ip.views.admin.PermissionAreas.ALL);
        descendants(workspace).filter(value -> value.getId().orElse("").equals("permission-sections"))
            .map(com.vaadin.flow.component.tabs.Tabs.class::cast).findFirst().orElseThrow().setSelectedIndex(0);
        assertThat(matrix.visibleRows()).containsExactlyInAnyOrder(a, b, common);
        workspace.openScope("BRANCH", null);
        assertThat(workspace.selectedArea().id()).isEqualTo(org.ip.views.admin.PermissionAreas.ALL);
    }
}
