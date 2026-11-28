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
    private final List<Runnable> tabVisibility = new ArrayList<>();
    private final FormContext context;
    private final Class<?> entityClass;
    private IdentifiableEntity<Long> current;
    private boolean scheduled, synchronizing;

    ListDetailPanel(ListDetailLayout definition, FormContext context) {
        this.context = context;
        entityClass = context.getEntityClass();
        setSizeFull(); content.setSizeFull(); content.setVisible(false);
        definition.nodes().forEach(node -> content.add(render(node, true, false)));
        add(prompt, content);
        addAttachListener(event -> schedule());
        addDetachListener(event -> {
            scheduled = false;
            hosts.forEach(host -> host.parentChanged(null));
        });
    }
    void select(IdentifiableEntity<Long> selected) {
        current = selected;
        if (selected == null || selected.getId() == null) synchronize();
        else schedule();
    }
    void setReadOnly(boolean value) { hosts.forEach(host -> host.setContextReadOnly(value)); }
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
        synchronizing = true;
        try {
            boolean selected = current != null && current.getId() != null;
            prompt.setVisible(!selected); content.setVisible(selected);
            hosts.forEach(host -> { host.parentChanged(selected ? current : null); host.contextChanged(); });
            tabVisibility.forEach(Runnable::run);
        } finally { synchronizing = false; }
        activate(content);
    }
    private Component render(LayoutNode node, boolean visible, boolean readOnly) {
        if (node instanceof ElementNode element) {
            var component = render(element.content(), visible && element.visible(), readOnly || element.readOnly());
            component.setId(element.id());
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
            return container;
        } else if (node instanceof TabSheetNode tabs) {
            var sheet = new TabSheet(); sheet.setVisible(visible); sheet.setSizeFull();
            for (var tab : tabs.tabs()) {
                var container = new Div(); container.setWidthFull();
                if (tab.id() != null) container.setId(tab.id());
                tab.children().forEach(child -> container.add(render(child, true, readOnly)));
                var button = sheet.add(tab.title(), container);
                tabVisibility.add(() -> {
                    boolean allowed = tab.visible() && container.getChildren().anyMatch(this::visibleContent);
                    button.setVisible(allowed); container.setVisible(allowed);
                });
            }
            tabVisibility.add(() -> {
                var first = java.util.stream.IntStream.range(0, sheet.getTabCount()).mapToObj(sheet::getTabAt)
                        .filter(Component::isVisible).findFirst();
                sheet.setVisible(visible && first.isPresent());
                if (first.isPresent() && (sheet.getSelectedTab() == null || !sheet.getSelectedTab().isVisible()))
                    sheet.setSelectedTab(first.get());
            });
            sheet.addSelectedChangeListener(event -> { if (!synchronizing) activate(content); });
            return sheet;
        } else throw new IllegalArgumentException("Unsupported detail node: " + node);
        host.retainOnParentChange();
        host.onVisibilityChanged(() -> { if (!synchronizing) tabVisibility.forEach(Runnable::run); });
        hosts.add(host);
        return host;
    }
    private boolean visibleContent(Component component) {
        if (!component.isVisible()) return false;
        if (component instanceof EmbeddedListHost) return true;
        return component.getChildren().anyMatch(this::visibleContent);
    }
    private void activate(Component component) {
        if (!isAttached() || !component.isVisible()) return;
        if (component instanceof EmbeddedListHost host) { host.activate(); return; }
        if (component instanceof TabSheet tabs) {
            if (tabs.getSelectedTab() != null) activate(tabs.getComponent(tabs.getSelectedTab()));
        } else component.getChildren().forEach(this::activate);
    }
}
