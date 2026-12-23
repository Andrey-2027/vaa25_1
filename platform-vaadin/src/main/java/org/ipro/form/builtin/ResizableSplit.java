package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.Composite;
import com.vaadin.flow.component.dependency.StyleSheet;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import org.ipro.form.builder.layout.GroupOrientation;
import org.ipro.form.builder.layout.SplitNode;

import java.util.Objects;

/** Geometry only. The host owns the contents, access checks and availability of each pane. */
@StyleSheet("context://VAADIN/static/ipro/resizable-split.css")
final class ResizableSplit extends Composite<Div> {
    enum Reflow { CARD, MINIMUMS_ONLY }

    private final Div first = new Div();
    private final Div second = new Div();
    private final SplitLayout split;
    private LayoutVisibility.Sides sides;
    private boolean requestedVisible = true;

    /** A null height follows content. Use 100% in a bounded host. */
    ResizableSplit(GroupOrientation orientation, int position, String height, Reflow reflow,
                   Component firstContent, Component secondContent) {
        Objects.requireNonNull(orientation);
        Objects.requireNonNull(reflow);
        Objects.requireNonNull(firstContent);
        Objects.requireNonNull(secondContent);
        if (firstContent == secondContent) throw new IllegalArgumentException("Split panes must be distinct");
        if (position < SplitNode.MIN_POSITION || position > SplitNode.MAX_POSITION)
            throw new IllegalArgumentException("Invalid initial split position: " + position);
        if (height != null && height.isBlank()) throw new IllegalArgumentException("Blank split height");
        boolean auto = height == null || "auto".equalsIgnoreCase(height);
        boolean horizontal = orientation == GroupOrientation.HORIZONTAL;
        if (!horizontal && auto) throw new IllegalArgumentException("Vertical split requires a bounded height");

        Div root = getContent();
        root.addClassName("ipro-split");
        root.setClassName("ipro-split-auto", auto);
        root.setClassName("ipro-split-card", horizontal && reflow == Reflow.CARD);
        if (!auto) root.setHeight(height);
        first.addClassName("ipro-split-pane");
        second.addClassName("ipro-split-pane");
        first.add(firstContent);
        second.add(secondContent);
        split = new SplitLayout(first, second, horizontal
                ? SplitLayout.Orientation.HORIZONTAL : SplitLayout.Orientation.VERTICAL);
        split.setSplitterPosition(position);
        root.add(split);
        setSides(LayoutVisibility.Sides.BOTH);

        // Vaadin ends a drag with pixel flex bases, possibly beyond the CSS minima.
        // Measure the rendered panes once, excluding the handle, then restore percentage sizing.
        String axis = horizontal ? "width" : "height";
        String a = "element.firstElementChild.getBoundingClientRect()." + axis;
        String b = "element.lastElementChild.getBoundingClientRect()." + axis;
        split.getElement().addEventListener("splitter-dragend", event -> {
            var data = event.getEventData();
            double left = data.path(a).asDouble(0);
            double right = data.path(b).asDouble(0);
            if (sides == LayoutVisibility.Sides.BOTH && left > 0 && right > 0 && Double.isFinite(left + right))
                split.setSplitterPosition(100 * (left / (left + right)));
        }).addEventData(a).addEventData(b);
    }

    void setSides(LayoutVisibility.Sides value) {
        if (sides == Objects.requireNonNull(value)) return;
        sides = value;
        first.setVisible(value == LayoutVisibility.Sides.FIRST || value == LayoutVisibility.Sides.BOTH);
        second.setVisible(value == LayoutVisibility.Sides.SECOND || value == LayoutVisibility.Sides.BOTH);
        split.setClassName("ipro-split-single", value != LayoutVisibility.Sides.BOTH);
        updateVisibility();
    }

    @Override
    public void setVisible(boolean visible) {
        requestedVisible = visible;
        updateVisibility();
    }

    private void updateVisibility() {
        getContent().setVisible(requestedVisible && sides != LayoutVisibility.Sides.NONE);
    }
}
