package org.ip.views.utr;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.server.StreamResourceRegistry;
import com.vaadin.flow.server.VaadinSession;
import org.ip.views.query.QueryWorkbenchAccess;
import org.ip.views.workspace.Workspace;
import org.ip.views.workspace.WorkspaceManager;
import org.ipro.filtergrid.projection.ColumnMeta;
import org.ipro.filtergrid.projection.DataType;
import org.ipro.form.host.FormRouteUrlBridge;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryParameter;
import org.ipro.query.ui.editor.ReportQueryEditor;
import org.ipro.query.ui.grid.*;
import org.ipro.utr.*;
import org.ipro.utr.ui.UtrUiEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UtrWorkspaceTest {
    private static final QueryDefinition QUERY = new QueryDefinition("select x.code as code from Item x where x.code=:code",
            null, null, null, List.of(QueryParameter.required("code")));
    private final UtrFileStore files = mock(UtrFileStore.class);
    private final QueryProjectionCompiler compiler = mock(QueryProjectionCompiler.class);
    private final FormRouteUrlBridge urls = mock(FormRouteUrlBridge.class);
    private final QueryWorkbenchAccess access = mock(QueryWorkbenchAccess.class);
    private final java.util.concurrent.atomic.AtomicBoolean manage = new java.util.concurrent.atomic.AtomicBoolean(true);
    private final Workspace workspace = new Workspace(mock(WorkspaceManager.class));
    private UtrWorkspace reports;

    @BeforeEach void setUp() {
        var ui = new UI(); var session = mock(VaadinSession.class);
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class, RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        when(session.hasLock()).thenReturn(true); when(session.getLocale()).thenReturn(Locale.forLanguageTag("ru"));
        when(session.getResourceRegistry()).thenReturn(new StreamResourceRegistry(session));
        ui.getInternals().setSession(session); UI.setCurrent(ui); ui.add(workspace);
        when(access.allows()).thenReturn(true);
        when(compiler.describe(any())).thenReturn(List.of(new ColumnMeta("code", "Код", DataType.STRING, true, true, true)));
        when(files.find(anyLong())).thenAnswer(call -> entry(call.getArgument(0)));
        when(files.open(anyLong())).thenAnswer(call -> new UtrFileStore.Opened(
                new UtrFileStore.Saved(entry(call.getArgument(0)), "r1", new UtrDocument("Отчёт", QUERY, null, null)),
                false, null, List.of()));
        var grid = new QueryGridEnvironment((spec, context, values) -> { throw new AssertionError("Must wait for required code"); },
                (type, id) -> "#" + id, null, QueryTaskRunner.direct(), new QueryRunHistory(), () -> "alice");
        var env = new UtrUiEnvironment(files, compiler, grid, UtrWorkspaceTest::queryEditor,
                mock(QueryReferenceOpener.class), () -> "alice", id -> "/utr?id=" + id, 30_000,
                mock(org.ipro.utr.UtrExportService.class), manage::get);
        reports = new UtrWorkspace(workspace, urls, env, access);
    }
    @AfterEach void cleanUp() { workspace.closeAll(); UI.setCurrent(null); }
    private static UtrFileStore.Entry entry(long id) { return new UtrFileStore.Entry(id, "Отчёт", "", "alice", UtrVisibility.AUTHOR); }
    private static ReportQueryEditor queryEditor() {
        return new ReportQueryEditor(mock(org.ipro.query.ui.editor.QueryEditorAnalysisService.class),
                mock(org.ipro.query.ui.editor.QueryMetadataCatalogService.class), mock(org.ipro.query.ReportPreviewService.class),
                mock(org.ipro.crud.EntityLookup.class), mock(org.ipro.query.ui.selection.EntitySelection.class), mock(org.ipro.query.ReportQueryAssemblyService.class));
    }
    private static Stream<Component> all(Component component) {
        return Stream.concat(Stream.of(component), component.getChildren().flatMap(UtrWorkspaceTest::all));
    }
    private List<UtrView> views() { return all(workspace).filter(UtrView.class::isInstance).map(UtrView.class::cast).toList(); }

    @Test void ordinaryOpenReusesItsTabAndAnotherTabHasIndependentLaunchValues() {
        var catalog = new Div(); workspace.openComponent(catalog, "catalog", "Каталог");
        reports.open(17);
        var first = views().getFirst();
        first.editor().gridPanel().parameterFields().setValue("code", "first-period");
        String firstId = workspace.activeEntryId();
        reports.openAnother(17);
        var second = views().getLast();
        assertThat(second).isNotSameAs(first);
        assertThat(second.editor().gridPanel().parameterFields().values()).isEmpty();
        second.editor().gridPanel().parameterFields().setValue("code", "second-period");
        reports.open(17);
        assertThat(workspace.activeEntryId()).isEqualTo(firstId);
        assertThat(views()).hasSize(2);
        assertThat(first.editor().gridPanel().parameterFields().values()).containsEntry("code", "first-period");
        assertThat(second.editor().gridPanel().parameterFields().values()).containsEntry("code", "second-period");
        assertThat(catalog.getParent()).isPresent();
        verify(files, times(2)).open(17);
    }

    @Test void returningByAddressPreservesTheDraftAndClosingReleasesItsInstance() {
        reports.create(QUERY);
        var view = views().getFirst();
        view.editor().session().properties("Локальное название", "", UtrVisibility.AUTHOR);
        reports.open(17);
        var execution = views().getLast();
        reports.openAddress(view.address());
        assertThat(views().getFirst()).isSameAs(view);
        assertThat(view.editor().session().document().title()).isEqualTo("Локальное название");
        assertThat(workspace.hasUnsavedChanges()).isTrue();
        reports.open(17);
        workspace.close(workspace.activeEntryId());
        assertThat(views()).containsExactly(view);
        reports.open(17);
        assertThat(views()).hasSize(2).doesNotContain(execution);
        verify(files, times(2)).open(17);
    }

    @Test void onlyAnExplicitCreateStartsADraftAndReturningDoesNotCreateAnotherDraft() {
        reports.openAddress("/utr");
        assertThat(views()).isEmpty();
        reports.create(QUERY);
        var view = views().getFirst();
        verify(urls, atLeastOnce()).tabAddressed(workspace.activeEntryId(), view.address());
        reports.create(QUERY);
        reports.openAddress(view.address());
        assertThat(views()).hasSize(2);
        assertThat(views().getFirst()).isSameAs(view);
    }

    @Test void savingKeepsTheEditorTabAndOrdinaryOpenStartsASeparateReadOnlyTab() {
        reports.create(QUERY);
        var view = views().getFirst(); String entryId = workspace.activeEntryId();
        view.editor().session().properties("Новое название", "Описание", UtrVisibility.AUTHOR);
        when(files.create(any(), anyString(), any())).thenAnswer(call -> {
            UtrDocument document = call.getArgument(0);
            return new UtrFileStore.Saved(new UtrFileStore.Entry(17, document.title(), call.getArgument(1), "alice",
                    UtrVisibility.AUTHOR), "r2", document);
        });
        try (var notifications = mockStatic(com.vaadin.flow.component.notification.Notification.class)) {
            assertThat(view.doSave()).isTrue();
        }
        assertThat(workspace.activeEntryId()).isEqualTo(entryId);
        assertThat(views()).containsExactly(view);
        assertThat(view.tabTitle()).isEqualTo("Новое название");
        assertThat(workspace.hasUnsavedChanges()).isFalse();
        verify(urls).tabAddressChanged(entryId, view.address(), true);
        assertThat(view.address()).contains("id=17&edit=1");
        reports.openAddress("/utr?id=17&tab=" + view.token());
        var viewer = views().getLast();
        assertThat(viewer).isNotSameAs(view);
        assertThat(viewer.isReadOnly()).isTrue();
        assertThat(viewer.doSave()).isFalse();
        assertThat(viewer.editor().session().author()).isTrue();
        assertThat(view.isReadOnly()).isFalse();
    }

    @Test void explicitEditorReusesItsTabAndRefusesExecutionOnlyUsersBeforeOpeningTheDocument() {
        manage.set(false);
        assertThatThrownBy(() -> reports.create(QUERY)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        reports.openAddress("/utr?id=17&edit=1");
        assertThat(views()).isEmpty();
        verify(files, never()).find(17);
        verify(files, never()).open(17);

        reports.open(17);
        var viewer = views().getFirst();
        manage.set(true);
        reports.edit(17);
        var editor = views().getLast();
        assertThat(editor.editorMode()).isTrue();
        assertThat(editor).isNotSameAs(viewer);
        reports.openAddress("/utr?id=17&edit=1");
        assertThat(views()).containsExactly(viewer, editor);
        when(files.find(18)).thenReturn(new UtrFileStore.Entry(18, "Общий", "", "bob", UtrVisibility.ALL));
        assertThat(reports.canEdit(18)).isFalse();
        reports.openAddress("/utr?id=18&edit=1");
        verify(files, never()).open(18);
    }

    @Test void failedSaveDoesNotPermitClosingAndPrivateLinksCreateNoTab() {
        reports.create(QUERY);
        var view = views().getFirst();
        view.editor().session().properties("Правка", "", UtrVisibility.AUTHOR);
        when(files.create(any(), anyString(), any())).thenThrow(new IllegalStateException("Write failed"));
        assertThat(workspace.saveUnsavedChanges()).isFalse();
        assertThat(view.isDirty()).isTrue();
        when(files.open(18)).thenThrow(new IllegalArgumentException("not used"));
        when(files.find(18)).thenThrow(new org.springframework.security.access.AccessDeniedException("private"));
        reports.openAddress("/utr?id=18");
        assertThat(views()).hasSize(1);
        verify(files, never()).open(18);
        assertThat(all(workspace).map(component -> component.getElement().getText()).toList())
                .contains("Отчёт не найден или недоступен");
    }

    @Test void accessDenialDoesNotReadTheStoreOrCreateTabs() {
        when(access.allows()).thenReturn(false);
        reports.openAddress("/utr?id=17");
        assertThat(views()).isEmpty();
        verifyNoInteractions(files);
    }
}
