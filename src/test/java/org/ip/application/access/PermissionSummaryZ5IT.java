package org.ip.application.access;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.renderer.ComponentRenderer;
import java.util.*;
import org.ip.model.*;
import org.ip.persistence.access.PermissionScopePageService;
import org.ip.views.admin.*;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.rls.AccessGrant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class PermissionSummaryZ5IT extends PermissionSubjectSupport {
    @Autowired PermissionCatalogService catalogs;
    @Autowired PermissionPatchService patches;
    @Autowired PermissionScopePageService pages;
    private org.ip.service.AccessGrantAdminService administration;

    private PermissionWorkspace workspace(PermissionCatalog catalog, PermissionScopePageService pageService) {
        var navigator = mock(FormNavigator.class);
        doReturn(list(User.class, user, "username")).when(navigator).createListForm(User.class);
        doReturn(list(Role.class, first, "name")).when(navigator).createListForm(Role.class);
        var service = mock(PermissionCatalogService.class); when(service.catalog()).thenReturn(catalog);
        administration = mock(org.ip.service.AccessGrantAdminService.class); when(administration.ungrantedDefinitions()).thenReturn(List.of());
        var workspace = new PermissionWorkspace(navigator, states, patches, new PermissionWorkspaceUpdates(), service, administration, pageService);
        workspace.select(SubjectRef.of(user).identity()); return workspace;
    }
    private PermissionWorkspace workspace() { return workspace(catalogs.catalog(), pages); }

    @Test void compactOutcomeDistinguishesNewAccessFromRevocation() {
        var workspace = workspace(); var address = userAddress();
        workspace.change(address, PermissionBinding.Flag.READ, true);
        var summary = summary(workspace);
        assertThat(summary.changes()).extracting(PermissionSummary.DraftEntry::outcome).containsExactly("Доступ появится");
        workspace.cancelActive(); grant(SubjectRef.of(user), address); workspace.reloadActive();
        workspace.change(address, PermissionBinding.Flag.READ, false);
        assertThat(summary.changes()).extracting(PermissionSummary.DraftEntry::outcome).containsExactly("Доступ будет закрыт");
    }

    @Test void personalAssignmentDoesNotClaimNewAccessWhenARoleAlreadyGrantsIt() {
        var address = userAddress(); grant(SubjectRef.of(first), address);
        var workspace = workspace(); workspace.change(address, PermissionBinding.Flag.READ, true);
        assertThat(summary(workspace).changes()).extracting(PermissionSummary.DraftEntry::outcome)
            .containsExactly("Доступ уже есть через роль " + first.getName());
    }

    @Test void removingScopeGlobalAssignmentKeepsAccessFromAWildcardRole() {
        var address = new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", null);
        grant(SubjectRef.of(user), address);
        grant(SubjectRef.of(first), new PermissionGrantAddress(PermissionBinding.Authority.RLS, "*", null));
        var workspace = workspace(); workspace.change(address, PermissionBinding.Flag.READ, false);
        assertThat(summary(workspace).changes()).extracting(PermissionSummary.DraftEntry::outcome)
            .containsExactly("Доступ сохранится через роль " + first.getName());
    }
    private <T extends org.ipro.identity.IdentifiableEntity<Long>> org.ipro.form.builtin.ListForm<T, Long> list(Class<T> type, T item, String column) {
        var metadata = mock(org.ipro.metadata.EntityMetadataInfo.class); doReturn(type).when(metadata).getEntityClass();
        when(metadata.getListColumnPaths()).thenReturn(List.of(org.ipro.metadata.ColumnPath.resolve(type, column)));
        return new org.ipro.form.builtin.ListForm<>(metadata, new org.ipro.filtergrid.inmemory.InMemoryFilterGrid<>(type, List.of(item)));
    }
    private static java.util.stream.Stream<Component> descendants(Component component) {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(component), component.getChildren().flatMap(PermissionSummaryZ5IT::descendants));
    }
    private static <T extends Component> T component(Component workspace, String id, Class<T> type) {
        return descendants(workspace).filter(value -> value.getId().orElse("").equals(id)).map(type::cast).findFirst().orElseThrow();
    }
    private PermissionSummary summary(PermissionWorkspace workspace) {
        component(workspace, "permission-sections", Tabs.class).setSelectedIndex(2);
        return component(workspace, "permission-summary", PermissionSummary.class);
    }
    private PermissionGrantAddress userAddress() {
        var row = catalogs.catalog().rows().filter(value -> value.entityType() == User.class && value.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        return new PermissionGrantAddress(PermissionBinding.Authority.C5, row.columns().getFirst().binding().key(), null);
    }
    private void grant(SubjectRef subject, PermissionGrantAddress address) {
        var grant = new AccessGrant(); grant.setSubjectType(subject.type()); grant.setSubjectKey(subject.subjectKey());
        grant.setDimension(address.key()); grant.setDimensionValueId(address.valueId()); grant.setCanRead(true); repository.saveAndFlush(grant);
    }
    @SuppressWarnings("unchecked")
    private Button navigation(PermissionSummary summary, PermissionSummary.DraftEntry row) {
        var renderer = (ComponentRenderer<Component, PermissionSummary.DraftBlock>) summary.grid().getColumns().getFirst().getRenderer();
        var block = summary.blocks().stream().filter(value -> value.address().equals(row.address())).findFirst().orElseThrow();
        return descendants(renderer.createComponent(block)).filter(Button.class::isInstance).map(Button.class::cast).findFirst().orElseThrow();
    }

    @Test void summaryExactlyProjectsDirtyFlagsIncludingRlsNormalizationAndDirectRemovalWithRemainingRoleAccess() {
        var address = userAddress(); grant(SubjectRef.of(user), address); grant(SubjectRef.of(first), address);
        em.createNativeQuery("insert into branch (code,name,version) values ('Z5-A','Первый филиал',0)").executeUpdate();
        var branch = em.createQuery("select b from Branch b where b.code='Z5-A'", Branch.class).getSingleResult();
        var workspace = workspace(); workspace.change(address, PermissionBinding.Flag.READ, false);
        var record = new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", branch.getId());
        workspace.change(record, PermissionBinding.Flag.UPDATE, true);
        var summary = summary(workspace);
        assertThat(summary.changes()).hasSize(3);
        assertThat(summary.blocks()).hasSize(2);
        assertThat(summary.blocks()).filteredOn(block -> block.address().equals(record)).singleElement().satisfies(block -> {
            assertThat(block.entries()).extracting(PermissionSummary.DraftEntry::flag)
                .containsExactly(PermissionBinding.Flag.READ, PermissionBinding.Flag.UPDATE);
            assertThat(block.dependency()).contains("требуется чтение");
        });
        var expected = workspace.drafts().patch(SubjectRef.of(user).identity()).orElseThrow().changes().stream()
            .flatMap(change -> change.desiredFlags().entrySet().stream().map(flag -> change.address() + ":" + flag.getKey() + ":" + flag.getValue())).toList();
        assertThat(summary.changes().stream().map(row -> row.address() + ":" + row.flag() + ":" + row.after())).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(summary.changes()).anyMatch(row -> row.address().equals(address) && row.before() && !row.after() && row.outcome().equals("Доступ сохранится через роль " + first.getName()));
        assertThat(summary.changes()).filteredOn(row -> row.address().equals(record)).allMatch(row -> row.object().contains("Z5-A · Первый филиал"));
        assertThat(workspace.active().orElseThrow().cells()).anyMatch(cell -> cell.address().equals(address) && cell.binding().flag() == PermissionBinding.Flag.READ && cell.effective() && !cell.direct());
        assertThat(descendants(summary).filter(Button.class::isInstance).map(Button.class::cast).map(Button::getText))
            .doesNotContain("Отменить", "Снять", "Удалить");
        assertThat(component(workspace, "permission-save", Button.class).getText()).isEqualTo("Сохранить · 3");
    }

    @Test void summaryUpdatesOnEditingSavingAndCancelingOnlyTheActiveSubject() {
        var workspace = workspace(); var summary = summary(workspace); var address = userAddress();
        workspace.change(address, PermissionBinding.Flag.READ, true); assertThat(summary.changes()).hasSize(1);
        workspace.change(address, PermissionBinding.Flag.READ, false); assertThat(summary.changes()).isEmpty();
        workspace.change(address, PermissionBinding.Flag.READ, true);
        workspace.select(SubjectRef.of(first).identity()); workspace.change(address, PermissionBinding.Flag.READ, true);
        workspace.select(SubjectRef.of(user).identity()); workspace.cancelActive(); assertThat(summary.changes()).isEmpty();
        assertThat(workspace.drafts().dirtySubjects()).containsExactly(SubjectRef.of(first).identity());
        workspace.select(SubjectRef.of(first).identity()); assertThat(summary.changes()).hasSize(1);
        assertThat(workspace.doSave()).isTrue(); assertThat(summary.changes()).isEmpty();
        assertThat(patches.baseline(SubjectRef.of(first), address)).hasSize(1);
    }

    @Test void reportsLiveOnlyInSummaryAndSystemReportLoadsExplicitlyWithSafeErrors() {
        var workspace = workspace();
        assertThat(descendants(workspace.content()).filter(Details.class::isInstance)).isEmpty();
        verify(administration, never()).ungrantedDefinitions();
        var summary = summary(workspace); verify(administration, never()).ungrantedDefinitions();
        var expected = catalogs.catalog().rows().filter(row -> row.columns().stream().map(PermissionObjectRow.Column::binding)
            .noneMatch(binding -> workspace.active().orElseThrow().cells().stream().anyMatch(cell -> cell.binding().equals(binding) && cell.effective()))).count();
        assertThat(component(summary, "permission-summary-missing", Details.class).getSummaryText()).endsWith("(" + expected + ")");
        component(summary, "permission-summary-load-ungranted", Button.class).click(); verify(administration).ungrantedDefinitions();
        when(administration.ungrantedDefinitions()).thenThrow(new IllegalStateException("secret SQL details"));
        component(summary, "permission-summary-load-ungranted", Button.class).click();
        var text = descendants(summary).filter(com.vaadin.flow.component.html.Span.class::isInstance)
            .map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText).toList();
        assertThat(text).anyMatch(value -> value.contains("Не удалось загрузить отчёт")).noneMatch(value -> value.contains("secret SQL"));
    }

    @Test void allAreasRemainInSummaryAndOpenNavigatesToTheCorrectObjectContext() {
        var original = catalogs.catalog();
        var userRow = original.rows().filter(row -> row.entityType() == User.class && row.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        var roleRow = original.rows().filter(row -> row.entityType() == Role.class && row.kind() == PermissionObjectRow.Kind.ENTITY).findFirst().orElseThrow();
        var a = new PermissionObjectRow("a-user", userRow.kind(), userRow.title(), userRow.entityType(), "a", 0, userRow.columns(), List.of());
        var b = new PermissionObjectRow("b-role", roleRow.kind(), roleRow.title(), roleRow.entityType(), "b", 0, roleRow.columns(), List.of());
        var catalog = new PermissionCatalog(List.of(new PermissionCatalog.Group("a", "Склад", null, String.class, 0, List.of(a)),
            new PermissionCatalog.Group("b", "Продажи", null, Integer.class, 1, List.of(b))), List.of(), List.of());
        var workspace = workspace(catalog, pages);
        workspace.selectArea("a"); workspace.change(userAddress(), PermissionBinding.Flag.READ, true);
        workspace.selectArea("b"); workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.C5, b.columns().getFirst().binding().key(), null), PermissionBinding.Flag.READ, true);
        var summary = summary(workspace);
        assertThat(summary.changes()).extracting(PermissionSummary.DraftEntry::area).containsExactly("Склад", "Продажи");
        navigation(summary, summary.changes().getFirst()).click();
        assertThat(workspace.selectedArea().id()).isEqualTo("a");
        assertThat(component(workspace, "permission-sections", Tabs.class).getSelectedIndex()).isZero();
        assertThat(workspace.content().getChildren().filter(PermissionObjectMatrix.class::isInstance).map(PermissionObjectMatrix.class::cast)
            .findFirst().orElseThrow().visibleRows()).containsExactly(a);
    }

    @Test void recordLabelsLoadOncePerScopeAndNavigationPositionsTheEditorOnTheActualRecord() {
        em.createNativeQuery("insert into branch (code,name,version) values ('Z5-A','Первый',0),('Z5-B','Второй',0),('Z5-C','Третий',0)").executeUpdate();
        var records = em.createQuery("select b from Branch b order by b.code", Branch.class).getResultList();
        var delegated = mock(PermissionScopePageService.class, org.mockito.AdditionalAnswers.delegatesTo(pages));
        var workspace = workspace(catalogs.catalog(), delegated);
        records.forEach(record -> workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", record.getId()), PermissionBinding.Flag.UPDATE, true));
        verifyNoInteractions(delegated);
        var summary = summary(workspace); assertThat(summary.changes()).hasSize(6);
        assertThat(summary.blocks()).hasSize(3);
        verify(delegated, times(1)).entitiesWithPatch(any(), eq("BRANCH"), eq(Branch.class), any(), any(), eq(false), anyMap(), any());
        assertThat(summary.changes()).allMatch(row -> row.object().contains("Z5-"));
        navigation(summary, summary.changes().getFirst()).click();
        var editor = descendants(workspace).filter(PermissionScopeEditor.class::isInstance).map(PermissionScopeEditor.class::cast).findFirst().orElseThrow();
        assertThat(editor.filterGrid().getGrid().getDataProvider().fetch(new Query<>(0, 50, List.of(), null, null)).toList()).hasSize(1);
        assertThat(component(workspace, "permission-sections", Tabs.class).getSelectedIndex()).isEqualTo(1);
        assertThat(descendants(editor).filter(com.vaadin.flow.component.html.Span.class::isInstance)
            .map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText)).contains("Показана одна запись");
    }

    @SuppressWarnings("unchecked")
    @Test void groupsKeepObjectsScopesGlobalAndDifferentRecordsSeparateWithoutInventingC5Dependencies() {
        em.createNativeQuery("insert into branch (code,name,version) values ('GROUP-A','Филиал',0),('GROUP-B','Филиал',0)").executeUpdate();
        var records = em.createQuery("select b from Branch b order by b.code", Branch.class).getResultList();
        var workspace = workspace();
        records.forEach(record -> workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", record.getId()), PermissionBinding.Flag.DELETE, true));
        workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.RLS, "BRANCH", null), PermissionBinding.Flag.READ, true);
        workspace.change(new PermissionGrantAddress(PermissionBinding.Authority.RLS, "JOURNAL", null), PermissionBinding.Flag.READ, true);
        workspace.change(userAddress(), PermissionBinding.Flag.READ, true);
        workspace.change(userAddress(), PermissionBinding.Flag.UPDATE, true);
        var summary = summary(workspace);
        assertThat(summary.blocks()).hasSize(5); assertThat(summary.changes()).hasSize(8);
        assertThat(summary.blocks().stream().flatMap(block -> block.entries().stream())).containsExactlyElementsOf(summary.changes());
        assertThat(summary.blocks()).filteredOn(block -> block.address().equals(userAddress())).singleElement()
            .satisfies(block -> assertThat(block.dependency()).contains("можно изменять независимо"));
        var renderer = (ComponentRenderer<Component, PermissionSummary.DraftBlock>) summary.grid().getColumns().getFirst().getRenderer();
        var recordBlock = summary.blocks().stream().filter(block -> Objects.equals(block.address().valueId(), records.getFirst().getId())).findFirst().orElseThrow();
        var card = renderer.createComponent(recordBlock);
        assertThat(descendants(card).filter(Button.class::isInstance).map(Button.class::cast).map(Button::getText)).containsExactly("Перейти к праву");
        assertThat(descendants(card).filter(com.vaadin.flow.component.html.Span.class::isInstance)
            .map(com.vaadin.flow.component.html.Span.class::cast).map(com.vaadin.flow.component.html.Span::getText))
            .contains("Чтение", "Удаление", "К назначению", "Для изменения и удаления записей требуется чтение.");
        assertThat(component(workspace, "permission-save", Button.class).getText()).isEqualTo("Сохранить · 8");
        workspace.change(recordBlock.address(), PermissionBinding.Flag.READ, false);
        assertThat(summary.blocks()).hasSize(4); assertThat(summary.changes()).hasSize(6);
        assertThat(summary.blocks()).noneMatch(block -> block.address().equals(recordBlock.address()));
    }
}
