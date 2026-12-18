package org.ipro.form.builder.layout;

import org.ipro.form.builder.External;
import java.util.Objects;

/** Compiled position of an external binding, distinct from an unbound custom component. */
public record ExternalNode(External<?, ?, ?> field, String label) implements LayoutNode {
    public ExternalNode { Objects.requireNonNull(field); }
}
