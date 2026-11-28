package org.ipro.utr;

import org.ipro.filtergrid.projection.ColumnMeta;
import org.ipro.filtergrid.projection.DataType;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.metadata.GridViewState;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryParameter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UtrEditorSessionTest {
    @TempDir Path directory;
    private final QueryProjectionCompiler compiler = mock(QueryProjectionCompiler.class);
    private UtrFileStore files;
    private UtrEditorSession session;
    private static final QueryDefinition QUERY = new QueryDefinition("select x.code as code from Item x where x.code = :code",
            null, null, null, List.of(QueryParameter.required("code")));

    @BeforeEach void setUp() {
        login("alice");
        when(compiler.describe(any())).thenReturn(List.of(new ColumnMeta("code", "Код", DataType.STRING, true, true, true)));
        files = new UtrFileStore(directory, UtrEditorSessionTest::user, compiler);
        session = new UtrEditorSession(files, compiler, UtrEditorSessionTest::user);
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    private static String user() { return SecurityContextHolder.getContext().getAuthentication().getName(); }
    private static void login(String name) { SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(name, "n/a", List.of())); }

    @Test void savesBeforeFirstRunAndExecutionIsReadOnlyEvenForTheAuthor() {
        session.newReport(QUERY);
        session.properties("Общий отчёт", "Описание", UtrVisibility.ALL);
        var original = session.save();
        assertThat(original.document().query().parameter("code").defaultValue()).isNull();
        assertThat(session.dirty()).isFalse();
        var execution = new UtrEditorSession(files, compiler, UtrEditorSessionTest::user, false);
        execution.load(original.entry().id());
        assertThat(execution.author()).isTrue();
        assertThat(execution.editable()).isFalse();
        assertThatThrownBy(execution::save).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> execution.newReport(QUERY)).isInstanceOf(AccessDeniedException.class);
        login("bob");
        session.load(original.entry().id());
        assertThat(session.author()).isFalse();
        assertThatThrownBy(session::save).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> session.properties("Чужая правка", "", UtrVisibility.AUTHOR))
                .isInstanceOf(AccessDeniedException.class);
        var layout = new GridViewState(List.of(), List.of(), null, null, Map.of("query.sort", "code:DESC"));
        var changedLayout = new UtrDocument(session.document().title(), QUERY, layout, ProjectionExecutionMode.LAZY);
        assertThatThrownBy(() -> session.edit(changedLayout)).isInstanceOf(AccessDeniedException.class);
        assertThat(files.list(null)).containsExactly(original.entry());
        assertThat(files.open(original.entry().id()).saved().revision()).isEqualTo(original.revision());
    }

    @Test void revisionConflictKeepsTheDraftWithoutCreatingAnotherReport() {
        session.newReport(QUERY);
        var original = session.save();
        files.update(original.entry().id(), original.revision(),
                new UtrDocument("Другая правка", QUERY, null, null), "", UtrVisibility.AUTHOR);
        session.properties("Моя правка", "Мой текст", UtrVisibility.AUTHOR);
        assertThatThrownBy(session::save).isInstanceOfSatisfying(UtrStoreException.class,
                failure -> assertThat(failure.code()).isEqualTo(UtrStoreException.Code.CONFLICT));
        assertThat(session.document().title()).isEqualTo("Моя правка");
        assertThat(session.dirty()).isTrue();
        assertThat(session.description()).isEqualTo("Мой текст");
        assertThat(files.list(null)).singleElement().satisfies(entry -> assertThat(entry.id()).isEqualTo(original.entry().id()));
    }

    @Test void permissionIsRecheckedBeforeSavingAnAlreadyOpenedEditor() {
        var permitted = new java.util.concurrent.atomic.AtomicBoolean(true);
        var editing = new UtrEditorSession(files, compiler, UtrEditorSessionTest::user, true, permitted::get);
        editing.newReport(QUERY);
        permitted.set(false);
        assertThatThrownBy(editing::save).isInstanceOf(AccessDeniedException.class);
        assertThat(files.list(null)).isEmpty();
    }

    @Test void privateReportsAreUnavailableInTheEditorAndCatalogForAnotherUser() {
        session.newReport(QUERY);
        var saved = session.save();
        login("bob");
        assertThatThrownBy(() -> session.load(saved.entry().id())).isInstanceOfSatisfying(UtrStoreException.class,
                failure -> assertThat(failure.code()).isEqualTo(UtrStoreException.Code.NOT_FOUND));
        var catalog = new UtrCatalogContributor(files);
        assertThat(catalog.findAll(null, true)).isEmpty();
        assertThatThrownBy(() -> catalog.find(saved.entry().id())).isInstanceOf(UtrStoreException.class);
    }

    @Test void repairingAQueryClearsTheRepairStateAndTheDraftCanBeExecutedAgain() {
        session.newReport(QUERY);
        var saved = session.save();
        when(compiler.describe(QUERY)).thenThrow(new IllegalArgumentException("Поле удалено"));
        session.load(saved.entry().id());
        assertThat(session.needsRepair()).isTrue();
        var repaired = new QueryDefinition("select x.code as code from Item x", null, null, null, List.of());
        session.edit(new UtrDocument(session.document().title(), repaired, null, null));
        assertThat(session.needsRepair()).isFalse();
        assertThat(session.save().document().query()).isEqualTo(repaired);
    }
}
