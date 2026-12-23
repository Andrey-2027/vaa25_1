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
        LayoutTree.walk(nodes, node -> {
            switch (node) {
                case ElementNode ignored -> { }
                case PanelNode ignored -> { }
                case GroupNode ignored -> { }
                case DockNode ignored -> { }
                case SplitNode ignored -> { }
                case TabSheetNode ignored -> { }
                case EmbeddedListNode list -> validateBindings(list.filters());
                case QueryListNode list -> validateBindings(list.parameters());
                case FieldNode ignored -> throw unsupportedDetailNode(node);
                case DisplayNode ignored -> throw unsupportedDetailNode(node);
                case CustomNode ignored -> throw unsupportedDetailNode(node);
                case ExternalNode ignored -> throw unsupportedDetailNode(node);
                case SectionNode ignored -> throw unsupportedDetailNode(node);
                case RemainingFieldsNode ignored -> throw unsupportedDetailNode(node);
            }
        });
    }

    private static IllegalArgumentException unsupportedDetailNode(LayoutNode node) {
        return new IllegalArgumentException("List detail accepts only lists, groups, dock, splits, panels and tabs; got "
                + node.getClass().getSimpleName());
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
        @Deprecated
        public Layout.Element panel(String id) { return layout.panel(id); }
        public Layout.Element horizontal(Layout.Element... elements) { return layout.horizontal(elements); }
        public Layout.Element horizontal(String id, Layout.Element... elements) { return layout.horizontal(id, elements); }
        public Layout.Element vertical(Layout.Element... elements) { return layout.vertical(elements); }
        public Layout.Element vertical(String id, Layout.Element... elements) { return layout.vertical(id, elements); }
        public Layout.Element dock() { return layout.dock(); }
        public Layout.Element dock(String id) { return layout.dock(id); }
        public Layout.Element horizontalSplit(int percent) { return layout.horizontalSplit(percent); }
        public Layout.Element horizontalSplit(String id, int percent) { return layout.horizontalSplit(id, percent); }
        public Layout.Element verticalSplit(int percent) { return layout.verticalSplit(percent); }
        public Layout.Element verticalSplit(String id, int percent) { return layout.verticalSplit(id, percent); }
        public ItemFormLayout of(Layout.Element... elements) { return layout.of(elements); }
    }
}
