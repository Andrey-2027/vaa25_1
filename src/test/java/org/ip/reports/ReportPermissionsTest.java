package org.ip.reports;

import org.ip.unidr.model.UniDrDefinitions;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.model.QueryDefinition;
import org.ipro.rls.AccessService;
import org.ipro.rls.RlsDimensionRegistry;
import org.ipro.unidr.model.UniDrDefinitionJsonCodec;
import org.ipro.unidr.model.UniDrDefinitionValidator;
import org.ipro.unidr.run.UniDrAccess;
import org.ipro.unidr.store.UniDrFileStore;
import org.ipro.utr.UtrDocument;
import org.ipro.utr.UtrFileStore;
import org.ipro.utr.UtrStoreException;
import org.ipro.utr.UtrVisibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReportPermissionsTest {
    @TempDir Path directory;
    private final AccessService grants = mock(AccessService.class);
    private final ReportPermissions permissions = new ReportPermissions(grants, () -> false,
            mock(RlsDimensionRegistry.class));

    @AfterEach void logout() { SecurityContextHolder.clearContext(); }

    @Test void utrGrantsPermitOnlyTheSelectedReportAndKeepTheOriginalAuthor() {
        var files = new UtrFileStore(directory, ReportPermissionsTest::user, mock(QueryProjectionCompiler.class),
                permissions.utr());
        var document = utrDocument("Табличный отчёт");
        login("alice");
        when(grants.canUpdate(ReportRights.UTR, null, "alice")).thenReturn(true);
        var saved = files.create(document, "", UtrVisibility.AUTHOR);
        var other = files.create(utrDocument("Второй"), "", UtrVisibility.ALL);
        long id = saved.entry().id();
        login("bob");
        when(grants.getReadableIds(ReportRights.UTR_DOCUMENT, "bob")).thenReturn(List.of(id));

        assertThat(files.list(null)).extracting(UtrFileStore.Entry::id).containsExactly(id);
        assertThat(files.canEdit(id)).isFalse();
        assertThatThrownBy(() -> files.find(other.entry().id())).isInstanceOf(UtrStoreException.class);
        assertThatThrownBy(() -> files.create(document, "", UtrVisibility.AUTHOR)).isInstanceOf(UtrStoreException.class);
        assertThatThrownBy(() -> files.update(id, saved.revision(), document, "", UtrVisibility.AUTHOR))
                .isInstanceOf(UtrStoreException.class);

        when(grants.canUpdate(ReportRights.UTR_DOCUMENT, id, "bob")).thenReturn(true);
        assertThat(files.canEdit(id)).isTrue();
        var updated = files.update(id, saved.revision(), utrDocument("Изменён"), "", UtrVisibility.AUTHOR);
        assertThat(updated.entry().id()).isEqualTo(id);
        assertThat(updated.entry().author()).isEqualTo("alice");
        when(grants.canUpdate(ReportRights.UTR_DOCUMENT, id, "bob")).thenReturn(false);
        assertThatThrownBy(() -> files.update(id, updated.revision(), document, "", UtrVisibility.AUTHOR))
                .isInstanceOf(UtrStoreException.class);
    }

    @Test void uniDrLaunchOnlyCannotReadTheEditorOrCopyAndEditingKeepsTheOriginalFile() {
        var codec = new UniDrDefinitionJsonCodec(new UniDrDefinitionValidator(UniDrDefinitions.catalog()));
        var files = new UniDrFileStore(directory, codec, new UniDrAccess(() -> true, ReportPermissionsTest::user),
                permissions.uniDr());
        var definition = UniDrDefinitions.receivingItemsSummary();
        login("alice");
        when(grants.canUpdate(ReportRights.UNIDR, null, "alice")).thenReturn(true);
        var saved = files.create(definition, "");
        long id = saved.id();
        login("bob");
        when(grants.getReadableIds(ReportRights.UNIDR_DOCUMENT, "bob")).thenReturn(List.of(id));

        assertThat(files.load(id)).isEqualTo(saved);
        assertThatThrownBy(() -> files.loadForEdit(id)).hasMessageContaining("изменять");
        assertThatThrownBy(() -> files.exportJson(id)).hasMessageContaining("изменять");
        assertThatThrownBy(() -> files.copy(id, "Копия")).hasMessageContaining("изменять");
        when(grants.canUpdate(ReportRights.UNIDR_DOCUMENT, id, "bob")).thenReturn(true);
        assertThat(files.loadForEdit(id)).isEqualTo(saved);
        var updated = files.update(id, saved.revision(), definition.withTitle("Изменён"), "");
        assertThat(updated.id()).isEqualTo(id);
        assertThat(updated.author()).isEqualTo("alice");
        when(grants.getReadableIds(ReportRights.UNIDR_DOCUMENT, "bob")).thenReturn(List.of());
        assertThatThrownBy(() -> files.requireRun(id)).hasMessageContaining("недоступен");
        assertThatThrownBy(() -> files.update(id, updated.revision(), definition, "")).hasMessageContaining("недоступен");
    }

    private static UtrDocument utrDocument(String title) {
        return new UtrDocument(title, new QueryDefinition("select 1", null, null, null, List.of()), null, null);
    }

    private static String user() { return SecurityContextHolder.getContext().getAuthentication().getName(); }
    private static void login(String user) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
    }
}
