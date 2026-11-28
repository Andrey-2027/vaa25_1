package org.ip.views.unidr;

import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.router.QueryParameters;
import com.vaadin.flow.spring.annotation.UIScope;
import org.ip.views.workspace.Workspace;
import org.ipro.form.host.FormRouteUrlBridge;
import org.ipro.unidr.run.UniDrRunException;
import org.ipro.unidr.store.UniDrFileStore;
import org.ipro.unidr.ui.UniDrView;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
@UIScope
@ConditionalOnProperty(prefix = "app.unidr", name = "enabled", havingValue = "true")
public class UniDrWorkspace {
    private static final String PATH = "/unidr";
    private final Workspace workspace;
    private final FormRouteUrlBridge urls;
    private final UniDrFileStore files;
    private final Map<String, EditorTab> tabs = new LinkedHashMap<>();

    private record EditorTab(UniDrView editor, String draftAddress) {
        String address() {
            Long id = editor.reportId();
            return id == null ? draftAddress : reportAddress(id);
        }
    }

    public UniDrWorkspace(Workspace workspace, FormRouteUrlBridge urls, UniDrFileStore files) {
        this.workspace = workspace;
        this.urls = urls;
        this.files = files;
        workspace.addEntryClosedListener(tabs::remove);
    }

    public static boolean claims(String address) {
        return address != null && (address.equals(PATH) || address.startsWith(PATH + "?"));
    }

    public void openAddress(String address) {
        try {
            int question = address.indexOf('?');
            var parameters = question < 0 ? QueryParameters.empty()
                    : QueryParameters.fromString(address.substring(question + 1));
            String rawId = parameter(parameters, "id");
            String target = parameter(parameters, "targetEntityClass");
            String token = parameter(parameters, "tab");
            if (rawId != null && (!rawId.matches("[1-9][0-9]{0,18}") || target != null)) {
                throw new IllegalArgumentException();
            }
            if (token != null) token = UUID.fromString(token).toString();
            open(rawId == null ? null : Long.valueOf(rawId), target, token, address);
        } catch (IllegalArgumentException invalid) {
            workspace.showTransientContent(new Paragraph("Некорректная ссылка на отчёт UniDR"));
        } catch (UniDrFileStore.StoreException | UniDrRunException unavailable) {
            workspace.showTransientContent(new Paragraph(unavailable.getMessage()));
        }
    }

    private void open(Long id, String target, String token, String requestedAddress) {
        if (id == null) files.requireCreate();
        else files.requireEdit(id);
        String draft = draftAddress(target, token == null ? UUID.randomUUID().toString() : token);
        var existing = tabs.entrySet().stream().filter(entry -> {
            EditorTab tab = entry.getValue();
            return id == null ? tab.editor().reportId() == null && tab.draftAddress().equals(draft)
                    : Objects.equals(id, tab.editor().reportId());
        }).findFirst();
        if (existing.isPresent()) {
            String entryId = existing.get().getKey();
            urls.tabAddressed(entryId, requestedAddress);
            workspace.activate(entryId);
            urls.tabAddressChanged(entryId, existing.get().getValue().address(), true);
            return;
        }

        String entryId = "unidr:" + UUID.randomUUID();
        workspace.open(UniDrView.class, entryId, "UniDR", editor -> {
            editor.mountEditor(id, target, report -> openAddress(reportAddress(report)), () -> changed(entryId));
            tabs.put(entryId, new EditorTab(editor, draft));
            urls.tabAddressed(entryId, requestedAddress);
        });
        changed(entryId);
    }

    private void changed(String entryId) {
        EditorTab tab = tabs.get(entryId);
        if (tab == null) return;
        workspace.updateTitle(entryId, tab.editor().tabTitle());
        urls.tabAddressChanged(entryId, tab.address(), true);
        workspace.refreshUnloadGuard();
    }

    private static String parameter(QueryParameters parameters, String name) {
        var values = parameters.getParameters(name);
        if (values.isEmpty()) return null;
        if (values.size() != 1 || values.getFirst().isBlank()) throw new IllegalArgumentException();
        return values.getFirst();
    }

    private static String draftAddress(String target, String token) {
        var parameters = target == null ? QueryParameters.of("tab", token)
                : QueryParameters.simple(Map.of("tab", token, "targetEntityClass", target));
        return PATH + "?" + parameters.getQueryString();
    }

    private static String reportAddress(long id) {
        return PATH + "?id=" + id;
    }
}
