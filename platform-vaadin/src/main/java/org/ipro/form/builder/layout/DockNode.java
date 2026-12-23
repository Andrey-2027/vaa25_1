package org.ipro.form.builder.layout;

import java.util.List;
import java.util.Objects;

/**
 * Универсальный узел {@code dock} (ADR-0030): необязательные {@code top} и {@code bottom}
 * и обязательный единственный корневой элемент {@code main}.
 */
public record DockNode(
        String id,
        List<LayoutNode> top,
        LayoutNode main,
        List<LayoutNode> bottom) implements LayoutNode {

    public DockNode {
        if (id != null && id.isBlank()) {
            throw new IllegalArgumentException("Dock id must not be blank");
        }
        top = List.copyOf(Objects.requireNonNull(top, "Dock top"));
        Objects.requireNonNull(main, "Dock main");
        bottom = List.copyOf(Objects.requireNonNull(bottom, "Dock bottom"));
    }

    public DockNode(List<LayoutNode> top, LayoutNode main, List<LayoutNode> bottom) {
        this(null, top, main, bottom);
    }
}
