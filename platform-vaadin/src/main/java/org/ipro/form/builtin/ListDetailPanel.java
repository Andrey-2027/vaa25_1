package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.tabs.TabSheet;
import org.ipro.form.builder.layout.*;
import org.ipro.form.registry.FormContext;
import org.ipro.identity.IdentifiableEntity;
import java.util.*;

/** Per-opening detail lifecycle. Selection events are coalesced until the next UI response. */
final class ListDetailPanel extends Div {
    private final Span prompt = new Span("Выберите строку");
    private final Div content = new Div();
    private final List<EmbeddedListHost> hosts = new ArrayList<>();
    private final LayoutVisibility visibility = new LayoutVisibility(this::activate);
    private final ItemLayoutRenderer renderer = new ItemLayoutRenderer(visibility);
    private final FormContext context;
    private final Class<?> entityClass;
    private IdentifiableEntity<Long> current;
    private boolean scheduled;

    ListDetailPanel(ListDetailLayout definition, FormContext context) {
        this.context = context;
        entityClass = context.getEntityClass();
        setSizeFull(); content.setSizeFull(); content.setVisible(false);
        definition.nodes().forEach(node -> content.add(render(node, true, false)));
        add(prompt, content);
        visibility.refresh();
        addAttachListener(event -> schedule());
        addDetachListener(event -> {
            scheduled = false;
            visibility.batch(() -> hosts.forEach(host -> host.parentChanged(null)));
        });
    }
    void select(IdentifiableEntity<Long> selected) {
        current = selected;
        if (selected == null || selected.getId() == null) synchronize();
        else schedule();
    }
    void setReadOnly(boolean value) {
        visibility.batch(() -> hosts.forEach(host -> {
            host.refreshAccess();
            host.setContextReadOnly(value);
        }));
    }
    private void schedule() {
        if (!scheduled && isAttached()) {
            scheduled = true;
            getUI().orElseThrow().beforeClientResponse(this, execution -> {
                scheduled = false;
                if (isAttached()) synchronize();
            });
        }
    }
    private void synchronize() {
        boolean selected = current != null && current.getId() != null;
        prompt.setVisible(!selected);
        content.setVisible(selected);
        visibility.batch(() -> hosts.forEach(host -> {
            host.parentChanged(selected ? current : null);
            host.contextChanged();
        }));
    }

    private void activate() {
        if (isAttached() && isVisible() && content.isVisible())
            content.getChildren().forEach(visibility::activateVisible);
    }

    private Component render(LayoutNode node, boolean visible, boolean readOnly) {
        if (node instanceof ElementNode element) {
            var component = render(element.content(), visible && element.visible(), readOnly || element.readOnly());
            if (!element.syntheticId()) component.setId(element.id());
            if (element.width() != null) component.getElement().getStyle().set("width", element.width());
            return component;
        }
        EmbeddedListHost host;
        if (node instanceof EmbeddedListNode list) {
            host = new EmbeddedListHost(list, entityClass,
                    () -> Objects.requireNonNull(context.embeddedListFactory(), "Embedded list factory is not installed"),
                    path -> { throw new IllegalArgumentException("Detail bindings support current() and constants"); }, visible, readOnly);
        } else if (node instanceof QueryListNode list) {
            host = new EmbeddedListHost(list, entityClass,
                    () -> Objects.requireNonNull(context.embeddedQueryListFactory(), "Query list factory is not installed"),
                    path -> { throw new IllegalArgumentException("Detail bindings support current() and constants"); }, visible, readOnly);
        } else if (node instanceof PanelNode panel) {
            var container = new Div(); container.setVisible(visible); container.setWidthFull();
            panel.children().forEach(child -> container.add(render(child, true, readOnly)));
            visibility.container(container, container);
            if (!visible) visibility.hide(container);
            return container;
        } else if (node instanceof GroupNode group) {
            return renderer.renderDetailGroup(group, visible, child -> render(child, true, readOnly));
        } else if (node instanceof DockNode dockNode) {
            return renderer.renderDetailDock(dockNode, visible, child -> render(child, true, readOnly));
        } else if (node instanceof SplitNode split) {
            throw new UnsupportedOperationException("SplitNode detail rendering is not yet implemented (LG-06): " + split.orientation());
        } else if (node instanceof TabSheetNode tabs) {
            var sheet = new TabSheet(); sheet.setVisible(visible); sheet.setSizeFull();
            for (var tab : tabs.tabs()) {
                var container = new Div(); container.setWidthFull();
                if (tab.id() != null) container.setId(tab.id());
                tab.children().forEach(child -> container.add(render(child, true, readOnly)));
                visibility.addTab(sheet, tab.title(), container, tab.visible());
            }
            if (!visible) visibility.hide(sheet);
            visibility.tabs(sheet);
            return sheet;
        } else throw new IllegalArgumentException("Unsupported detail node: " + node);
        host.retainOnParentChange();
        host.onVisibilityChanged(visibility::refresh);
        hosts.add(host);
        return host;
    }
}
