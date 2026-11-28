package org.ipro.form.builder.layout;

import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.EntityMetadataInfo;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Component-free detail description. current() is the selected master entity. */
public record ListDetailLayout(Placement placement, List<LayoutNode> nodes) {
    public enum Placement { BOTTOM, RIGHT }
    public ListDetailLayout {
        Objects.requireNonNull(placement);
        nodes = List.copyOf(nodes);
        validateNodes(nodes);
    }
    private static void validateNodes(List<LayoutNode> nodes) {
        for (var node : nodes) {
            switch (node) {
                case ElementNode element -> validateNodes(List.of(element.content()));
                case PanelNode panel -> validateNodes(panel.children());
                case TabSheetNode tabs -> tabs.tabs().forEach(tab -> validateNodes(tab.children()));
                case EmbeddedListNode list -> validateBindings(list.filters());
                case QueryListNode list -> validateBindings(list.parameters());
                default -> throw new IllegalArgumentException("List detail accepts only lists, panels and tabs");
            }
        }
    }
    private static void validateBindings(java.util.Map<String, SelectionValue> values) {
        if (values.values().stream().anyMatch(value -> value instanceof SelectionValue.FieldValue))
            throw new IllegalArgumentException("Detail bindings support current() and constants");
    }
    public static ListDetailLayout describe(EntityMetadataInfo metadata, Function<Builder, ItemFormLayout> declaration) {
        var builder = new Builder(metadata);
        builder.layout.verifyResult(declaration.apply(builder));
        return new ListDetailLayout(builder.placement, builder.layout.compileDetail().nodes());
    }
    public static final class Builder {
        private final Layout layout;
        private Placement placement = Placement.BOTTOM;
        private Builder(EntityMetadataInfo metadata) { layout = new Layout(metadata, "list detail of " + metadata.getEntityClass().getName()); }
        public Builder placement(Placement placement) { this.placement = Objects.requireNonNull(placement); return this; }
        public SelectionValue current() { return layout.self(); }
        public Layout.Element list(String id, Class<? extends IdentifiableEntity<Long>> entityClass) { return layout.list(id, entityClass); }
        public Layout.Element queryList(String id, String key) { return layout.queryList(id, key); }
        public Layout.Element tabs(String id) { return layout.tabs(id); }
        public Layout.Element tab(String id) { return layout.tab(id); }
        public Layout.Element panel(String id) { return layout.panel(id); }
        public ItemFormLayout of(Layout.Element... elements) { return layout.of(elements); }
    }
}
