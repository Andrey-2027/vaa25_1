package org.ip.views.utr;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.router.QueryParameters;
import com.vaadin.flow.spring.annotation.UIScope;
import org.ip.views.query.QueryWorkbenchAccess;
import org.ip.views.workspace.Workspace;
import org.ipro.form.host.FormRouteUrlBridge;
import org.ipro.query.model.QueryDefinition;
import org.ipro.utr.UtrStoreException;
import org.ipro.utr.ui.UtrUiEnvironment;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One coordinator per UI, with independent report components and launch values per tab. */
@Component
@UIScope
@ConditionalOnProperty(name = "app.utr.enabled", havingValue = "true")
public class UtrWorkspace {
    private final Workspace workspace;
    private final FormRouteUrlBridge urls;
    private final UtrUiEnvironment environment;
    private final QueryWorkbenchAccess access;
    private final Map<String, UtrView> tabs = new LinkedHashMap<>();

    public UtrWorkspace(Workspace workspace, FormRouteUrlBridge urls, UtrUiEnvironment environment,
                        QueryWorkbenchAccess access) {
        this.workspace = workspace; this.urls = urls; this.environment = environment; this.access = access;
        workspace.addEntryClosedListener(tabs::remove);
    }

    public boolean canCreate() { return access.allows() && environment.canManage().getAsBoolean(); }

    public boolean canEdit(long id) {
        if (!access.allows()) return false;
        try {
            var files = environment.files();
            return files.hasDocumentPermissions() ? files.canEdit(id)
                    : canCreate() && files.find(id).author().equals(environment.user().get());
        } catch (UtrStoreException | AccessDeniedException denied) {
            return false;
        }
    }

    public void create() { create(new QueryDefinition("", null, null, null, List.of())); }
    public void create(QueryDefinition query) {
        requireCreate();
        if (workspace.getUI().isEmpty()) {
            String token = UtrDraftHandoff.put(query);
            UI.getCurrent().navigate("utr", QueryParameters.simple(Map.of("draft", token)));
        } else openDraft(query, UUID.randomUUID().toString(), null);
    }

    public void open(long id) { open(id, false); }
    public void openAnother(long id) { open(id, true); }

    public void edit(long id) {
        requireEdit(id);
        if (workspace.getUI().isEmpty()) {
            UI.getCurrent().navigate("utr", QueryParameters.simple(Map.of("id", String.valueOf(id), "edit", "1")));
        } else {
            openSaved(id, null, null, true);
        }
    }

    private void open(long id, boolean another) {
        requireAccess();
        environment.files().find(id);
        if (workspace.getUI().isEmpty()) {
            Map<String, String> parameters = new LinkedHashMap<>(); parameters.put("id", String.valueOf(id));
            if (another) parameters.put("tab", UUID.randomUUID().toString());
            UI.getCurrent().navigate("utr", QueryParameters.simple(parameters));
        } else openSaved(id, another ? UUID.randomUUID().toString() : null, null, false);
    }

    /** The same entry handles cold links and browser Back/Forward, without resetting open drafts. */
    public void openAddress(String address) {
        if (!access.allows()) { refuse("Для открытия отчёта требуется вход"); return; }
        try {
            var request = UtrAddress.parse(address);
            if (request.id() != null) {
                if (request.edit()) requireEdit(request.id());
                else environment.files().find(request.id());
                openSaved(request.id(), request.tab(), address, request.edit());
            } else if (request.draft() != null) {
                requireCreate();
                var query = UtrDraftHandoff.take(request.draft());
                if (query == null) { refuse("Черновик недоступен. Откройте его заново из конструктора запросов."); return; }
                openDraft(query, UUID.randomUUID().toString(), address);
            } else {
                String token = request.tab();
                var existing = token == null ? null : tabs.entrySet().stream()
                        .filter(entry -> entry.getValue().editorMode() && entry.getValue().token().equals(token))
                        .findFirst().orElse(null);
                if (existing != null) activate(existing.getKey(), existing.getValue(), address);
                else refuse("Откройте отчёт из каталога");
            }
        } catch (UtrStoreException | AccessDeniedException denied) { refuse("Отчёт не найден или недоступен"); }
        catch (IllegalArgumentException invalid) { refuse("Некорректная ссылка на отчёт"); }
    }

    private void openSaved(long id, String token, String requestedAddress, boolean editing) {
        var existing = tabs.entrySet().stream().filter(entry -> entry.getValue().editorMode() == editing
                && Objects.equals(entry.getValue().documentId(), id)
                && (token == null || entry.getValue().token().equals(token))).findFirst().orElse(null);
        if (existing != null) { activate(existing.getKey(), existing.getValue(), requestedAddress); return; }
        openTab(id, null, token == null ? UUID.randomUUID().toString() : token, requestedAddress, editing);
    }

    private String openDraft(QueryDefinition query, String token, String address) {
        return openTab(null, query, token, address, true);
    }

    private String openTab(Long documentId, QueryDefinition query, String token, String requestedAddress, boolean editing) {
        String entryId = "utr:" + UUID.randomUUID();
        var view = new UtrView(environment, token, id -> persisted(entryId), () -> changed(entryId), () -> {
            var current = tabs.get(entryId);
            if (current != null && current.documentId() != null) openAnother(current.documentId());
        }, editing);
        if (documentId == null) view.editor().newReport(query); else view.editor().open(documentId);
        tabs.put(entryId, view);
        urls.tabAddressed(entryId, requestedAddress == null ? view.address() : requestedAddress);
        workspace.openComponent(view, entryId, view.tabTitle());
        urls.tabAddressed(entryId, view.address());
        if (requestedAddress != null) urls.tabAddressChanged(entryId, view.address(), true);
        return entryId;
    }

    private void activate(String entryId, UtrView view, String requestedAddress) {
        if (view.editorMode()) {
            if (view.documentId() == null) requireCreate();
            else requireEdit(view.documentId());
        } else {
            environment.files().find(view.documentId());
        }
        if (requestedAddress != null) urls.tabAddressed(entryId, requestedAddress);
        workspace.activate(entryId);
        urls.tabAddressed(entryId, view.address());
        if (requestedAddress != null) urls.tabAddressChanged(entryId, view.address(), true);
    }

    private void changed(String entryId) {
        var view = tabs.get(entryId);
        if (view == null) return;
        workspace.updateTitle(entryId, view.tabTitle());
        workspace.refreshUnloadGuard();
    }
    private void persisted(String entryId) {
        changed(entryId);
        var view = tabs.get(entryId);
        if (view != null) urls.tabAddressChanged(entryId, view.address(), true);
    }
    private void requireAccess() {
        if (!access.allows()) throw new AccessDeniedException("Требуется вход для открытия отчёта");
    }
    private void requireCreate() {
        if (!canCreate()) throw new AccessDeniedException("Нет права создавать отчёты UTR");
    }
    private void requireEdit(long id) {
        if (!canEdit(id)) throw new AccessDeniedException("Нет права редактировать отчёт UTR");
    }
    private void refuse(String message) { workspace.showTransientContent(new Paragraph(message)); }
}
