package org.ipro.form.builder.layout;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Единый исчерпывающий обход замкнутой иерархии {@link LayoutNode}.
 *
 * <p>Не содержит {@code default -> { }}: добавление нового узла в {@link LayoutNode} сразу
 * требует обновления обхода на этапе компиляции. Сохраняет контекст обёртки {@link ElementNode},
 * вкладки {@link TabDefinition}, области {@link DockNode} и стороны {@link SplitNode}.</p>
 */
public final class LayoutTree {

    private LayoutTree() {
    }

    /** Область внутри {@link DockNode}. */
    public enum DockArea {
        TOP,
        MAIN,
        BOTTOM
    }

    /** Контекст текущего узла при обходе дерева сверху вниз. */
    public record Context(
            LayoutNode parent,
            ElementNode enclosingElement,
            TabDefinition enclosingTab,
            DockArea dockArea,
            SplitNode.PaneRole splitPane,
            int depth) {

        static final Context ROOT = new Context(null, null, null, null, null, 0);

        Context child(LayoutNode nextParent, ElementNode nextElement, TabDefinition nextTab,
                      DockArea nextDockArea, SplitNode.PaneRole nextSplitPane) {
            return new Context(nextParent, nextElement, nextTab, nextDockArea, nextSplitPane, depth + 1);
        }
    }

    /** Обработчик узла с явным управлением спуском к детям (например, для обёртки ошибок). */
    @FunctionalInterface
    public interface Handler {
        void visit(LayoutNode node, Context context, Runnable descend);
    }

    public static void walk(ItemFormLayout layout, Consumer<LayoutNode> visitor) {
        Objects.requireNonNull(layout, "layout");
        walk(layout.nodes(), visitor);
    }

    public static void walk(ItemFormLayout layout, BiConsumer<LayoutNode, Context> visitor) {
        Objects.requireNonNull(layout, "layout");
        walk(layout.nodes(), visitor);
    }

    public static void walk(List<LayoutNode> nodes, Consumer<LayoutNode> visitor) {
        Objects.requireNonNull(visitor, "visitor");
        walk(nodes, (node, context) -> visitor.accept(node));
    }

    public static void walk(List<LayoutNode> nodes, BiConsumer<LayoutNode, Context> visitor) {
        Objects.requireNonNull(visitor, "visitor");
        traverse(nodes, (node, context, descend) -> {
            visitor.accept(node, context);
            descend.run();
        });
    }

    public static void traverse(List<LayoutNode> nodes, Handler handler) {
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(handler, "handler");
        for (LayoutNode node : nodes) {
            visitNode(node, Context.ROOT, handler);
        }
    }

    private static void visitNode(LayoutNode node, Context context, Handler handler) {
        Objects.requireNonNull(node, "LayoutNode");
        handler.visit(node, context, () -> descend(node, context, handler));
    }

    private static void descend(LayoutNode node, Context context, Handler handler) {
        switch (node) {
            case ElementNode element -> visitNode(
                    element.content(),
                    context.child(element, element, context.enclosingTab(), context.dockArea(), context.splitPane()),
                    handler);
            case PanelNode panel -> {
                Context next = context.child(panel, context.enclosingElement(), context.enclosingTab(), null, null);
                for (LayoutNode child : panel.children()) {
                    visitNode(child, next, handler);
                }
            }
            case GroupNode group -> {
                Context next = context.child(group, context.enclosingElement(), context.enclosingTab(), null, null);
                for (LayoutNode child : group.children()) {
                    visitNode(child, next, handler);
                }
            }
            case DockNode dock -> {
                Context topCtx = context.child(dock, context.enclosingElement(), context.enclosingTab(), DockArea.TOP, null);
                for (LayoutNode child : dock.top()) {
                    visitNode(child, topCtx, handler);
                }
                Context mainCtx = context.child(dock, context.enclosingElement(), context.enclosingTab(), DockArea.MAIN, null);
                visitNode(dock.main(), mainCtx, handler);
                Context bottomCtx = context.child(dock, context.enclosingElement(), context.enclosingTab(), DockArea.BOTTOM, null);
                for (LayoutNode child : dock.bottom()) {
                    visitNode(child, bottomCtx, handler);
                }
            }
            case SplitNode split -> {
                Context firstCtx = context.child(split, context.enclosingElement(), context.enclosingTab(), null, split.firstRole());
                for (LayoutNode child : split.first()) {
                    visitNode(child, firstCtx, handler);
                }
                Context secondCtx = context.child(split, context.enclosingElement(), context.enclosingTab(), null, split.secondRole());
                for (LayoutNode child : split.second()) {
                    visitNode(child, secondCtx, handler);
                }
            }
            case TabSheetNode tabs -> {
                for (TabDefinition tab : tabs.tabs()) {
                    Context tabCtx = context.child(tabs, context.enclosingElement(), tab, null, null);
                    for (LayoutNode child : tab.children()) {
                        visitNode(child, tabCtx, handler);
                    }
                }
            }
            case FieldNode ignored -> { }
            case DisplayNode ignored -> { }
            case CustomNode ignored -> { }
            case ExternalNode ignored -> { }
            case RemainingFieldsNode ignored -> { }
            case SectionNode ignored -> { }
            case EmbeddedListNode ignored -> { }
            case QueryListNode ignored -> { }
        }
    }
}
