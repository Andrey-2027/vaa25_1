package org.ip.views.preferences;

import com.vaadin.flow.component.UI;

/** Use the application's own density values without modifying the saved preference. */
public final class LabDensity {
    private LabDensity() {}
    public static void apply(UI ui, boolean compact) {
        ui.getPage().executeJs(DensityJs.APPLY_DENSITY, compact ? "small" : "medium");
    }
}
