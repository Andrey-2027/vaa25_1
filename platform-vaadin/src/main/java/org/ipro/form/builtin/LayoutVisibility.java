package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.TabSheet;
import org.ipro.form.FormDock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Per-opening layout state. Renderers register children before parents. Only layout
 * containers have rules: an editor, table or list is a leaf regardless of its data.
 */
public final class LayoutVisibility {
    enum Sides {
        NONE, FIRST, SECOND, BOTH;

        static Sides of(boolean first, boolean second) {
            return first ? (second ? BOTH : FIRST) : (second ? SECOND : NONE);
        }
    }

    private final Set<Component> hidden = Collections.newSetFromMap(new IdentityHashMap<>());
    private final IdentityHashMap<Component, Component> bodies = new IdentityHashMap<>();
    private final List<Runnable> rules = new ArrayList<>();
    private final Runnable activate;
    private boolean updating;
    private boolean pending;
    private int depth;

    LayoutVisibility(Runnable activate) {
        this.activate = activate;
    }

    /** The factory can finish without adding even one table. Direct attachments work too. */
    public static void attachSections(ItemForm<?> form, Runnable attach) {
        if (form.layoutVisibility == null) attach.run();
        else form.layoutVisibility.batch(attach);
    }

    void batch(Runnable change) {
        depth++;
        try {
            change.run();
        } finally {
            depth--;
        }
        refresh();
    }

    void hide(Component component) {
        hidden.add(component);
        component.setVisible(false);
    }

    private void show(Component component, boolean available) {
        boolean visible = available && !hidden.contains(component);
        if (component.isVisible() != visible) component.setVisible(visible);
    }

    void section(Component slot, BooleanSupplier attached) {
        rules.add(() -> show(slot, attached.getAsBoolean()));
    }

    // The title is outside body and cannot keep an otherwise empty group alive.
    void container(Component root, Component body) {
        bodies.put(root, body);
        rules.add(() -> show(root, body.getChildren().anyMatch(Component::isVisible)));
    }

    void dock(FormDock dock) {
        area(dock, FormDock.Area.TOP, dock.topSlot());
        area(dock, FormDock.Area.MAIN, dock.mainSlot());
        area(dock, FormDock.Area.BOTTOM, dock.bottomSlot());
        container(dock, dock);
        dock.onAreaVisibilityChanged(this::refresh);
    }

    private void area(FormDock dock, FormDock.Area area, Component slot) {
        bodies.put(slot, slot);
        rules.add(() -> show(slot, dock.isAreaVisible(area) && slot.getChildren().anyMatch(Component::isVisible)));
    }

    void addTab(TabSheet sheet, String title, Component body, boolean declared) {
        // TabSheet owns the panel's hidden attribute. Toggle only its contents
        // so restoring access cannot reveal an inactive panel beside the selected one.
        var panel = new Div(body);
        Tab button = sheet.add(title, panel);
        bodies.put(panel, body);
        rules.add(() -> {
            boolean available = declared && body.getChildren().anyMatch(Component::isVisible);
            show(body, available);
            show(button, available);
        });
    }

    void tabs(TabSheet sheet) {
        bodies.put(sheet, sheet);
        rules.add(() -> {
            Tab first = null;
            for (int i = 0; i < sheet.getTabCount(); i++) {
                Tab tab = sheet.getTabAt(i);
                if (tab.isVisible()) { first = tab; break; }
            }
            show(sheet, first != null);
            Tab selected = sheet.getSelectedTab();
            if (first != null && (selected == null || !selected.isVisible())) sheet.setSelectedTab(first);
        });
        sheet.addSelectedChangeListener(event -> {
            if (!updating) refresh();
        });
    }

    void refresh() {
        if (depth != 0) return;
        pending = true;
        if (updating) return;
        updating = true;
        try {
            do {
                pending = false;
                rules.forEach(Runnable::run);
                // A last-minute access check can invalidate the selected tab.
                activate.run();
            } while (pending);
        } finally {
            updating = false;
        }
    }

    void activateVisible(Component component) {
        if (!component.isVisible()) return;
        if (component instanceof EmbeddedListHost host) {
            host.activate();
            return;
        }
        Component body = bodies.get(component);
        if (body == null) return;
        if (component instanceof TabSheet tabs) {
            Tab selected = tabs.getSelectedTab();
            if (selected != null && selected.isVisible()) activateVisible(tabs.getComponent(selected));
        } else {
            body.getChildren().forEach(this::activateVisible);
        }
    }
}
