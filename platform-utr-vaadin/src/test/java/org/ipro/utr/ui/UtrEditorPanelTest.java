package org.ipro.utr.ui;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryParameter;
import org.ipro.query.ui.editor.ReportQueryEditor;
import org.ipro.query.ui.grid.QueryGridEnvironment;
import org.ipro.query.ui.grid.QueryGridPanel;
import org.ipro.query.ui.grid.QueryReferenceOpener;
import org.ipro.utr.UtrDocument;
import org.ipro.utr.UtrFileStore;
import org.ipro.utr.UtrVisibility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UtrEditorPanelTest {
    private static final QueryDefinition QUERY = new QueryDefinition("select x.code as code from Item x where x.code=:code",
            null, null, null, List.of(QueryParameter.required("code")));
    private final UtrFileStore files = mock(UtrFileStore.class);
    private final ReportQueryEditor editor = new ReportQueryEditor(
            mock(org.ipro.query.ui.editor.QueryEditorAnalysisService.class),
            mock(org.ipro.query.ui.editor.QueryMetadataCatalogService.class),
            mock(org.ipro.query.ReportPreviewService.class), mock(org.ipro.crud.EntityLookup.class),
            mock(org.ipro.query.ui.selection.EntitySelection.class), mock(org.ipro.query.ReportQueryAssemblyService.class));
    private UtrEditorPanel panel(String viewer) {
        return panel(viewer, true);
    }

    private UtrEditorPanel panel(String viewer, boolean editorMode) {
        var grid = new QueryGridEnvironment((spec, context, values) -> {
            throw new AssertionError("Must wait for required code");
        }, (type, id) -> "#" + id, null, org.ipro.query.ui.grid.QueryTaskRunner.direct(),
                new org.ipro.query.ui.grid.QueryRunHistory(), () -> viewer);
        return new UtrEditorPanel(new UtrUiEnvironment(files, mock(QueryProjectionCompiler.class),
                grid, () -> editor, mock(QueryReferenceOpener.class),
                () -> viewer, id -> "/utr?id=" + id, 30_000, mock(org.ipro.utr.UtrExportService.class), () -> true),
                id -> { }, editorMode);
    }
    private static Stream<Component> children(Component parent) {
        return Stream.concat(Stream.of(parent), parent.getChildren().flatMap(UtrEditorPanelTest::children));
    }
    private static Button save(UtrEditorPanel panel) {
        return children(panel).filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.getText().equals("Сохранить")).findFirst().orElseThrow();
    }
    @Test void newDraftIsPrivateAndCanBeSavedBeforeRunningRequiredParameters() {
        var panel = panel("alice"); panel.newReport(QUERY);
        assertThat(panel.session().visibility()).isEqualTo(UtrVisibility.AUTHOR);
        assertThat(save(panel).isVisible()).isTrue();
        assertThat(panel.isDirty()).isTrue();
        assertThat(panel.gridPanel().phase()).isEqualTo(QueryGridPanel.Phase.NOT_RUN);
        assertThat(panel.gridPanel().spec().subject()).isEqualTo(org.ipro.query.ui.grid.QueryGridSpec.Subject.REPORT);
        assertThat(panel.session().document().query().parameter("code").defaultValue()).isNull();
    }
    @ParameterizedTest
    @ValueSource(strings = {"alice", "bob"})
    void ordinaryLaunchHasOnlyResultsAndForbidsEditingForOwnerAndViewer(String viewer) {
        var document = new UtrDocument("Общий", QUERY, null, ProjectionExecutionMode.LAZY);
        when(files.open(17)).thenReturn(new UtrFileStore.Opened(new UtrFileStore.Saved(
                new UtrFileStore.Entry(17, "Общий", "", "alice", UtrVisibility.ALL), "r1", document), false, null, List.of()));
        var panel = panel(viewer, false); panel.open(17);
        assertThat(children(panel)).noneMatch(com.vaadin.flow.component.tabs.Tabs.class::isInstance);
        assertThat(children(panel).filter(Button.class::isInstance).map(Button.class::cast).map(Button::getText))
                .containsExactly("Выполнить", "Обновить"); // refresh is present but hidden in the grid status
        assertThatThrownBy(panel::queryEditor).isInstanceOf(AccessDeniedException.class);
        assertThat(panel.saveDocument()).isFalse();
        panel.gridPanel().parameterFields().setValue("code", "002");
        assertThat(panel.gridPanel().parameterFields().values()).containsEntry("code", "002");
        assertThat(panel.isDirty()).isFalse();
    }

    @Test void viewerOpensReferenceThroughTheExistingPermissionCheckedPort() {
        var query = new QueryDefinition("select x.id as id from Item x", null, null, null, List.of());
        var document = new UtrDocument("Ссылки", query, null, ProjectionExecutionMode.LAZY);
        var entry = new UtrFileStore.Entry(17, "Ссылки", "", "alice", UtrVisibility.ALL);
        when(files.open(17)).thenReturn(new UtrFileStore.Opened(
                new UtrFileStore.Saved(entry, "r1", document), false, null, List.of()));
        var definition = org.ipro.filtergrid.projection.ProjectionDefinition.define("references")
                .hql("select x.id as id from Item x").rowKey("id")
                .column(new org.ipro.filtergrid.projection.ColumnMeta("id", "Объект",
                        org.ipro.filtergrid.projection.DataType.LONG, true, true, false, String.class, false)).build();
        var strategy = mock(org.ipro.filtergrid.projection.ExecutionStrategy.class);
        when(strategy.definition()).thenReturn(definition);
        when(strategy.queryPolicy()).thenReturn(org.ipro.filtergrid.projection.ProjectionQueryPolicy.NONE);
        when(strategy.count(org.mockito.ArgumentMatchers.any())).thenReturn(1L);
        var opener = mock(QueryReferenceOpener.class);
        var grid = new QueryGridEnvironment((spec, context, values) -> new org.ipro.query.ui.grid.QueryProjectionSource.Prepared(
                definition, java.util.Map.of(), strategy, mock(jakarta.persistence.EntityManager.class), 30000),
                (type, id) -> "Объект", null, org.ipro.query.ui.grid.QueryTaskRunner.direct(),
                new org.ipro.query.ui.grid.QueryRunHistory(), () -> "bob");
        var panel = new UtrEditorPanel(new UtrUiEnvironment(files, mock(QueryProjectionCompiler.class), grid,
                () -> editor, opener, () -> "bob", id -> "/utr?id=" + id, 30000,
                mock(org.ipro.utr.UtrExportService.class), () -> false), id -> {}, false);
        panel.open(17); panel.gridPanel().open();
        assertThat(panel.gridPanel().phase()).as("%s", panel.gridPanel().failure()).isEqualTo(QueryGridPanel.Phase.READY);
        var tuple = mock(jakarta.persistence.Tuple.class);
        when(tuple.get("id")).thenReturn(9L);
        var renderer = (com.vaadin.flow.data.renderer.ComponentRenderer<?, jakarta.persistence.Tuple>)
                panel.gridPanel().grid().orElseThrow().getGrid().getColumnByKey("id").getRenderer();
        var cell = renderer.createComponent(tuple);
        children(cell).filter(Button.class::isInstance).map(Button.class::cast).findFirst().orElseThrow().click();
        org.mockito.Mockito.verify(opener).open(String.class, 9L);
        assertThat(panel.saveDocument()).isFalse();
        when(files.find(17)).thenThrow(mock(org.ipro.utr.UtrStoreException.class));
        assertThatThrownBy(() -> panel.gridPanel().grid().orElseThrow().getGrid().getDataProvider()
                .fetch(new com.vaadin.flow.data.provider.Query<>()).count()).isInstanceOf(AccessDeniedException.class);
    }

    @Test void runtimeInputDoesNotOverwriteTheAuthorsDefaultWhenSaving() {
        var parameter = QueryParameter.required("code").withCaption("Цех поставщик").withDefaultValue("\"001\"");
        var query = new QueryDefinition(QUERY.jpql(), null, null, null, List.of(parameter));
        var panel = panel("alice"); panel.newReport(query);
        panel.gridPanel().parameterFields().setValue("code", "002");
        var saved = new UtrFileStore.Saved(new UtrFileStore.Entry(17, "Отчёт", "", "alice", UtrVisibility.AUTHOR),
                "r1", panel.session().document());
        when(files.create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(UtrVisibility.AUTHOR))).thenReturn(saved);
        try (var ignored = org.mockito.Mockito.mockStatic(com.vaadin.flow.component.notification.Notification.class)) {
            assertThat(panel.saveDocument()).isTrue();
        }
        var document = org.mockito.ArgumentCaptor.forClass(UtrDocument.class);
        org.mockito.Mockito.verify(files).create(document.capture(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(UtrVisibility.AUTHOR));
        assertThat(document.getValue().query().parameter("code")).isEqualTo(parameter);
        assertThat(panel.gridPanel().parameterFields().values()).containsEntry("code", "002");
    }

    @Test void savingAManualQueryDeclaresItsBindingsWithoutTheTestParameterTransferCommand() {
        var panel = panel("alice"); panel.newReport(QUERY);
        panel.queryEditor().applyJpqlText("select x.code as code from Item x where x.code=:workshop");
        var saved = new UtrFileStore.Saved(new UtrFileStore.Entry(17, "Отчёт", "", "alice", UtrVisibility.AUTHOR),
                "r1", panel.session().document());
        when(files.create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenReturn(saved);
        try (var ignored = org.mockito.Mockito.mockStatic(com.vaadin.flow.component.notification.Notification.class)) {
            assertThat(panel.saveDocument()).isTrue();
        }
        var document = org.mockito.ArgumentCaptor.forClass(UtrDocument.class);
        org.mockito.Mockito.verify(files).create(document.capture(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(UtrVisibility.AUTHOR));
        assertThat(document.getValue().query().parameters()).extracting(QueryParameter::name).containsExactly("workshop");
    }
}
