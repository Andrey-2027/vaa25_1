package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Div;
import org.ipro.form.builder.layout.GroupOrientation;

/** Test-only bridge for the package-private platform component. */
public final class SplitSample extends Div {
    private final ResizableSplit split;

    public SplitSample(boolean vertical, boolean card, int percent, String height, Component a, Component b) {
        split = new ResizableSplit(vertical ? GroupOrientation.VERTICAL : GroupOrientation.HORIZONTAL,
                percent, height, card ? ResizableSplit.Reflow.CARD : ResizableSplit.Reflow.MINIMUMS_ONLY, a, b);
        add(split);
    }

    public void sides(boolean first, boolean second) {
        split.setSides(LayoutVisibility.Sides.of(first, second));
    }
}
