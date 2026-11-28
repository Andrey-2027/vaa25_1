package org.ip.views.utr;

import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.server.VaadinServletRequest;
import org.ipro.form.Dirtyable;
import org.ipro.form.Savable;
import org.ipro.utr.ui.UtrEditorPanel;
import org.ipro.utr.ui.UtrUiEnvironment;

import java.net.URI;
import java.util.function.LongConsumer;

/** A workspace tab. The route belongs to MainLayout, so opening a report preserves the shell. */
public final class UtrView extends VerticalLayout implements Dirtyable, Savable {
    private final String token;
    private final boolean editorMode;
    private final UtrEditorPanel editor;

    public UtrView(UtrUiEnvironment environment, String token, LongConsumer persisted,
                   Runnable changed, Runnable another, boolean editorMode) {
        this.token = token;
        this.editorMode = editorMode;
        setSizeFull(); setPadding(false); setSpacing(false); getStyle().set("min-height", "0");
        editor = new UtrEditorPanel(environment, persisted, editorMode);
        editor.setChangeListener(changed);
        editor.setOpenAnother(another);
        addAndExpand(editor);
    }

    public UtrEditorPanel editor() { return editor; }
    public String token() { return token; }
    public Long documentId() { return editor.session().saved() == null ? null : editor.session().saved().entry().id(); }
    public boolean editorMode() { return editorMode; }
    public String address() {
        Long id = documentId();
        return UtrAddress.format(id, token, editorMode && id != null);
    }
    public String tabTitle() { return editor.session().document().title() + (isDirty() ? " *" : ""); }
    @Override public boolean isDirty() { return editor.isDirty(); }
    @Override public boolean isReadOnly() { return !editor.session().editable(); }
    @Override public boolean doSave() { return editor.saveDocument(); }
    @Override public String getCloseConfirmMessage() {
        return "Есть несохранённые изменения табличного отчёта.";
    }

    public static String reportUrl(long id) { return absolute("/utr?id=" + id); }
    private static String absolute(String path) {
        var request = VaadinServletRequest.getCurrent();
        return request == null ? path : URI.create(request.getRequestURL().toString()).resolve(request.getContextPath() + path).toString();
    }
}
