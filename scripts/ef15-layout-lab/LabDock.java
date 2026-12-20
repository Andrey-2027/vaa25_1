package org.ip.lg00;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Div;

import java.util.Objects;

/** Lab-only geometry. No form, dialog or domain dependencies. */
final class LabDock extends Div {
    enum Area { TOP, MAIN, BOTTOM }

    private final Div top = slot("top");
    private final Div main = slot("main");
    private final Div bottom = slot("bottom");

    LabDock(Component center) {
        addClassName("lg00-dock");
        main.add(Objects.requireNonNull(center));
        add(top, main, bottom);
    }

    void top(Component... components) { top.add(components); }
    void bottom(Component... components) { bottom.add(components); }

    void show(Area area, boolean visible) {
        var slot = switch (area) {
            case TOP -> top;
            case MAIN -> main;
            case BOTTOM -> bottom;
        };
        slot.setClassName("dock-hidden", !visible);
    }

    private static Div slot(String name) {
        var slot = new Div();
        slot.addClassNames("dock-slot", "dock-" + name);
        return slot;
    }
}
