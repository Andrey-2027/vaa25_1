package org.ip.application.access;

import org.ip.persistence.access.PermissionScopePageService;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import static org.assertj.core.api.Assertions.*;

public class PermissionScopeEditorIT extends PermissionSubjectSupport {
    @Autowired PermissionScopePageService pages;
    @Autowired PermissionPatchService patches;
    @Autowired PermissionCatalogService catalogs;
    private org.ip.views.admin.PermissionWorkspace workspace() {
        var navigator = org.mockito.Mockito.mock(org.ipro.form.coordinator.FormNavigator.class);
        org.mockito.Mockito.doReturn(list(org.ip.model.User.class, user, "username")).when(navigator).createListForm(org.ip.model.User.class);
        org.mockito.Mockito.doReturn(list(org.ip.model.Role.class, first, "name")).when(navigator).createListForm(org.ip.model.Role.class);
        var workspace = new org.ip.views.admin.PermissionWorkspace(navigator, states, patches, new org.ip.views.admin.PermissionWorkspaceUpdates());
        workspace.select(SubjectRef.of(user).identity()); return workspace;
    }
    private <T extends org.ipro.identity.IdentifiableEntity<Long>> org.ipro.form.builtin.ListForm<T, Long> list(Class<T> type, T value, String field) {
        var metadata = org.mockito.Mockito.mock(org.ipro.metadata.EntityMetadataInfo.class);
        org.mockito.Mockito.doReturn(type).when(metadata).getEntityClass();
        org.mockito.Mockito.when(metadata.getListColumnPaths()).thenReturn(List.of(org.ipro.metadata.ColumnPath.resolve(type, field)));
        return new org.ipro.form.builtin.ListForm<>(metadata, new org.ipro.filtergrid.inmemory.InMemoryFilterGrid<>(type, List.of(value)));
    }
    private org.ip.views.admin.PermissionScopeEditor<org.ip.model.Branch> editor(org.ip.views.admin.PermissionWorkspace workspace) {
        var catalog = catalogs.catalog();
        return new org.ip.views.admin.PermissionScopeEditor<>(workspace, catalog, catalog.scope("BRANCH").orElseThrow(),
            org.ip.model.Branch.class, pages, states, () -> { });
    }
    @SuppressWarnings("unchecked")
    private org.ip.views.admin.PermissionCell render(org.ip.views.admin.PermissionScopeEditor<org.ip.model.Branch> editor, org.ip.model.Branch row) {
        var column = editor.filterGrid().getGrid().getColumns().stream().filter(value -> value.getRenderer() instanceof com.vaadin.flow.data.renderer.ComponentRenderer).findFirst().orElseThrow();
        var renderer = (com.vaadin.flow.data.renderer.ComponentRenderer<com.vaadin.flow.component.Component, org.ip.model.Branch>) column.getRenderer();
        return (org.ip.views.admin.PermissionCell) renderer.createComponent(row);
    }
    private List<org.ip.model.Branch> fetch(org.ip.views.admin.PermissionScopeEditor<org.ip.model.Branch> editor) {
        return editor.filterGrid().getGrid().getDataProvider().fetch(new com.vaadin.flow.data.provider.Query<>(0, 50, List.of(), null, null)).toList();
    }
    private static java.util.stream.Stream<com.vaadin.flow.component.Component> descendants(com.vaadin.flow.component.Component root) {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(root), root.getChildren().flatMap(PermissionScopeEditorIT::descendants));
    }
    @Test void ordinaryEditKeepsProviderCheckboxAndGlobalCardWhileChangedFilterSharesFetchAndCount() {
        em.createNativeQuery("insert into branch (code,name,version) values ('Z4-A','Первый',0),('Z4-B','Второй',0)").executeUpdate();
        var workspace = workspace(); var editor = editor(workspace); editor.refresh();
        var rows = fetch(editor); var cell = render(editor, rows.getFirst());
        var checkbox = cell.getChildren().findFirst().orElseThrow();
        var globals = descendants(editor).filter(org.ip.views.admin.PermissionCell.class::isInstance).toList();
        assertThat(globals).hasSize(3); // all-values card exists before the first grant; wildcard card is absent
        var provider = editor.filterGrid().getGrid().getDataProvider();
        var refreshes = new java.util.concurrent.atomic.AtomicInteger(); provider.addDataProviderListener(event -> refreshes.incrementAndGet());
        cell.activate();
        assertThat(cell.state().direct()).isTrue(); assertThat(cell.state().dirty()).isTrue();
        assertThat(cell.getChildren().findFirst().orElseThrow()).isSameAs(checkbox);
        assertThat(editor.filterGrid().getGrid().getDataProvider()).isSameAs(provider); assertThat(refreshes.get()).isZero();
        assertThat(descendants(editor).filter(org.ip.views.admin.PermissionCell.class::isInstance).toList()).containsAll(globals);
        editor.filter(org.ip.views.admin.PermissionScopeEditor.Filter.CHANGED);
        assertThat(fetch(editor)).extracting(org.ip.model.Branch::getId).containsExactly(rows.getFirst().getId());
        assertThat(provider.size(new com.vaadin.flow.data.provider.Query<>())).isEqualTo(1);
        render(editor, rows.getFirst()).activate();
        assertThat(fetch(editor)).isEmpty(); assertThat(provider.size(new com.vaadin.flow.data.provider.Query<>())).isZero();
        assertThat(workspace.isDirty()).isFalse();
    }
    @Test void accessFilterRemovesLastRightAndGlobalGrantKeepsOtherRecordsEffective() {
        em.createNativeQuery("insert into branch (code,name,version) values ('Z4-A','Первый',0),('Z4-B','Второй',0)").executeUpdate();
        var workspace = workspace(); var editor = editor(workspace); editor.refresh();
        var row = fetch(editor).getFirst(); render(editor, row).activate();
        editor.selectedOnly(true); assertThat(fetch(editor)).hasSize(1);
        render(editor, row).activate(); assertThat(fetch(editor)).isEmpty();
        assertThat(editor.filterGrid().getGrid().getDataProvider().size(new com.vaadin.flow.data.provider.Query<>())).isZero();
        var global = descendants(editor).filter(org.ip.views.admin.PermissionCell.class::isInstance)
            .map(org.ip.views.admin.PermissionCell.class::cast).filter(cell -> cell.state().binding().flag() == PermissionBinding.Flag.READ).findFirst().orElseThrow();
        global.activate(); assertThat(fetch(editor)).hasSize(2);
        assertThat(render(editor, row).state().effective()).isTrue();
    }
    @Test void typedSourceSpecificationAndDraftMembershipUseTheSameCount() {
        em.unwrap(org.hibernate.Session.class).doWork(connection -> {
            try (var statement = connection.prepareStatement("insert into branch (code,name,version) values ('P7-A','one',0),('P7-B','two',0)")) { statement.executeUpdate(); }
        });
        org.springframework.data.jpa.domain.Specification<org.ip.model.Branch> spec = (root, query, cb) -> cb.equal(root.get("code"), "P7-B");
        var identity = SubjectRef.of(user).identity();
        var all = pages.entities(identity, "BRANCH", org.ip.model.Branch.class, spec, PageRequest.of(0, 50), false, Map.of());
        assertThat(all.page().getTotalElements()).isEqualTo(1);
        long id = all.page().getContent().getFirst().getId();
        var chosen = pages.entities(identity, "BRANCH", org.ip.model.Branch.class, spec, PageRequest.of(0, 50), true,
            Map.of(id, new PermissionPatch.Flags(true, true, false)));
        assertThat(chosen.page().getTotalElements()).isEqualTo(1);
        assertThat(chosen.permissions().cells()).anyMatch(cell -> cell.dirty() && cell.effective());
        var store = new PermissionDraftStore(); var subject = SubjectRef.of(user);
        store.change(subject, new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", null), PermissionBinding.Flag.READ, true, List.of());
        var global = pages.entitiesWithPatch(identity, "BRANCH", org.ip.model.Branch.class, null, PageRequest.of(0, 50), true,
            Map.of(), store.patch(identity).orElseThrow());
        assertThat(global.page().getTotalElements()).isEqualTo(2);
        assertThat(global.permissions().cells()).filteredOn(cell -> cell.binding().flag() == PermissionBinding.Flag.READ)
            .allMatch(PermissionCellState::effective);
        assertThat(states.globalScope(identity, "BRANCH", store.patch(identity).orElseThrow()).cells())
            .anyMatch(cell -> cell.binding().key().equals("BRANCH") && cell.direct() && cell.dirty());
        assertThatThrownBy(() -> pages.entities(identity, "BRANCH", org.ip.model.Journal.class, null, PageRequest.of(0, 50), false, Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
