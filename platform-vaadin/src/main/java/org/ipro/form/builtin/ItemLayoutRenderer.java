package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import org.ipro.form.FormDock;
import org.ipro.form.builder.layout.DisplayNode;
import org.ipro.form.builder.layout.DockNode;
import org.ipro.form.builder.layout.ElementNode;
import org.ipro.form.builder.layout.ExternalNode;
import org.ipro.form.builder.layout.FieldNode;
import org.ipro.form.builder.layout.GroupNode;
import org.ipro.form.builder.layout.GroupOrientation;
import org.ipro.form.builder.layout.LayoutNode;
import org.ipro.form.builder.layout.PanelNode;
import org.ipro.form.builder.layout.RemainingFieldsNode;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Внутренний рендерер контейнерных узлов компоновки ({@link GroupNode}, {@link DockNode},
 * {@link PanelNode}) для карточки элемента и области деталей списка (EF1.5 LG-03).
 *
 * <p>Каждый метод гарантированно возвращает ровно один корневой компонент, в том числе при
 * наличии заголовка. Отвечает только за геометрию контейнеров; привязки, фабрики полей,
 * права и жизненный цикл остаются в вызывающих хостах.</p>
 */
final class ItemLayoutRenderer {

    /** Порог переключения подписи TOP -> ASIDE в вертикальной группе и ячейке ряда (EF1.5 §4.3). */
    static final String LABEL_ASIDE_BREAKPOINT = "18em";

    private final LayoutVisibility visibility;

    ItemLayoutRenderer(LayoutVisibility visibility) {
        this.visibility = visibility;
    }

    // === Карточка элемента (ItemForm) ===

    Component renderPanel(PanelNode node, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        List<LayoutNode> children = node.children();
        FormLayout panel = new FormLayout();
        panel.setWidthFull();
        panel.setResponsiveSteps(
                new FormLayout.ResponsiveStep("0", 1, FormLayout.ResponsiveStep.LabelsPosition.ASIDE),
                new FormLayout.ResponsiveStep("500px", Math.max(1, children.size()), FormLayout.ResponsiveStep.LabelsPosition.ASIDE)
        );
        for (LayoutNode child : children) {
            nodeRenderer.accept(child, panel);
        }
        Component result = panel;
        if (node.title() != null && !node.title().isBlank()) {
            VerticalLayout group = new VerticalLayout(new H4(node.title()), panel);
            group.setWidthFull();
            group.setPadding(false);
            result = group;
        }
        if (node.id() != null) {
            result.setId(node.id());
        }
        visibility.container(result, panel);
        return result;
    }

    Component renderGroup(GroupNode group, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        if (group.orientation() == GroupOrientation.VERTICAL) {
            return renderVerticalGroup(group, nodeRenderer);
        }
        return renderHorizontalGroup(group, nodeRenderer);
    }

    private Component renderVerticalGroup(GroupNode group, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        FormLayout fields = createResponsiveFormLayout("ipro-group-body", "ipro-group-vertical-fields");
        for (LayoutNode child : group.children()) {
            nodeRenderer.accept(child, fields);
        }
        Div root = new Div();
        root.addClassNames("ipro-group", "ipro-group-vertical");
        if (group.title() != null && !group.title().isBlank()) {
            root.addClassName("ipro-group-titled");
            root.add(heading(group.title()));
        }
        root.add(fields);
        visibility.container(root, fields);
        if (group.id() != null) {
            root.setId(group.id());
        }
        return root;
    }

    private Component renderHorizontalGroup(GroupNode group, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        boolean compact = group.horizontalMode() == GroupNode.HorizontalMode.COMPACT;
        Div row = new Div();
        row.addClassNames("ipro-group-row", compact ? "ipro-group-compact" : "ipro-group-fill");

        List<LayoutNode> children = group.children();
        for (int index = 0; index < children.size(); index++) {
            LayoutNode child = children.get(index);
            if (needsFormLayout(child)) {
                FormLayout cell = createResponsiveFormLayout("ipro-group-item", "ipro-group-cell");
                if (index == 0) {
                    cell.addClassName("ipro-group-cell-first");
                } else if (compact) {
                    cell.addClassName("ipro-group-cell-compact");
                }
                nodeRenderer.accept(child, cell);
                if (child instanceof ElementNode element) {
                    if (!element.visible()) {
                        cell.setVisible(false);
                    }
                    if (element.width() != null) {
                        cell.addClassName("ipro-group-item-fixed");
                    }
                }
                visibility.container(cell, cell);
                row.add(cell);
            } else {
                Component item = renderSingleComponent(child, nodeRenderer);
                item.getElement().getClassList().add("ipro-group-item");
                item.getElement().getClassList().add("ipro-group-item-container");
                if (child instanceof ElementNode element && element.width() != null) {
                    item.getElement().getClassList().add("ipro-group-item-fixed");
                }
                row.add(item);
            }
        }

        Div root = new Div();
        root.addClassNames("ipro-group", "ipro-group-horizontal",
                compact ? "ipro-group-mode-compact" : "ipro-group-mode-fill");
        if (group.title() != null && !group.title().isBlank()) {
            root.addClassName("ipro-group-titled");
            root.add(heading(group.title()));
        }
        root.add(row);
        visibility.container(root, row);
        if (group.id() != null) {
            root.setId(group.id());
        }
        return root;
    }

    Component renderDock(DockNode dockNode, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        Component mainComponent = renderDockMain(dockNode.main(), nodeRenderer);
        FormDock dock = new FormDock(mainComponent);
        dock.addClassName("ipro-dock-nested");
        populateDockArea(dockNode.top(), dock::addTop, nodeRenderer);
        populateDockArea(dockNode.bottom(), dock::addBottom, nodeRenderer);
        if (dockNode.id() != null) {
            dock.setId(dockNode.id());
        }
        visibility.dock(dock);
        return dock;
    }

    private Component renderDockMain(LayoutNode mainNode, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        if (needsFormLayout(mainNode)) {
            FormLayout wrapper = createResponsiveFormLayout("ipro-item-form-fields", "ipro-dock-area-fields");
            nodeRenderer.accept(mainNode, wrapper);
            visibility.container(wrapper, wrapper);
            return wrapper;
        }
        return renderSingleComponent(mainNode, nodeRenderer);
    }

    private void populateDockArea(List<LayoutNode> nodes,
                                         Consumer<Component> slotAdder,
                                         BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        FormLayout currentFields = null;
        for (LayoutNode child : nodes) {
            if (needsFormLayout(child)) {
                if (currentFields == null) {
                    currentFields = createResponsiveFormLayout("ipro-item-form-fields", "ipro-dock-area-fields");
                    visibility.container(currentFields, currentFields);
                    slotAdder.accept(currentFields);
                }
                nodeRenderer.accept(child, currentFields);
            } else {
                currentFields = null;
                slotAdder.accept(renderSingleComponent(child, nodeRenderer));
            }
        }
    }

    private Component renderSingleComponent(LayoutNode node, BiConsumer<LayoutNode, FormLayout> nodeRenderer) {
        FormLayout holder = new FormLayout();
        nodeRenderer.accept(node, holder);
        return holder.getChildren().findFirst().orElseThrow(
                () -> new IllegalStateException("Layout node produced no root component: " + node));
    }

    private static FormLayout createResponsiveFormLayout(String... classNames) {
        FormLayout layout = new FormLayout();
        layout.addClassNames(classNames);
        layout.setWidthFull();
        layout.setResponsiveSteps(
                new FormLayout.ResponsiveStep("0", 1, FormLayout.ResponsiveStep.LabelsPosition.TOP),
                new FormLayout.ResponsiveStep(LABEL_ASIDE_BREAKPOINT, 1, FormLayout.ResponsiveStep.LabelsPosition.ASIDE)
        );
        return layout;
    }

    private static boolean needsFormLayout(LayoutNode node) {
        LayoutNode actual = node instanceof ElementNode element ? element.content() : node;
        return actual instanceof FieldNode
                || actual instanceof DisplayNode
                || actual instanceof ExternalNode
                || actual instanceof RemainingFieldsNode;
    }

    private static H4 heading(String title) {
        H4 heading = new H4(title);
        heading.addClassName("ipro-group-title");
        return heading;
    }

    // === Область деталей списка (ListDetailPanel) ===

    Component renderDetailGroup(GroupNode group, boolean visible, Function<LayoutNode, Component> childRenderer) {
        boolean horizontal = group.orientation() == GroupOrientation.HORIZONTAL;
        boolean compact = horizontal && group.horizontalMode() == GroupNode.HorizontalMode.COMPACT;

        Div body = new Div();
        if (horizontal) {
            body.addClassNames("ipro-detail-group-row", compact ? "ipro-group-compact" : "ipro-group-fill");
        } else {
            body.addClassName("ipro-detail-group-column");
        }
        for (LayoutNode child : group.children()) {
            Component rendered = childRenderer.apply(child);
            rendered.getElement().getClassList().add("ipro-detail-group-item");
            if (child instanceof ElementNode element && element.width() != null) {
                rendered.getElement().getClassList().add("ipro-group-item-fixed");
            }
            body.add(rendered);
        }

        Div root = new Div();
        root.addClassNames("ipro-detail-group",
                horizontal ? "ipro-detail-group-horizontal" : "ipro-detail-group-vertical");
        if (group.title() != null && !group.title().isBlank()) {
            root.add(heading(group.title()));
        }
        root.add(body);
        visibility.container(root, body);
        if (!visible) visibility.hide(root);
        if (group.id() != null) {
            root.setId(group.id());
        }
        return root;
    }

    Component renderDetailDock(DockNode dockNode, boolean visible, Function<LayoutNode, Component> childRenderer) {
        FormDock dock = new FormDock(childRenderer.apply(dockNode.main()));
        dock.addClassName("ipro-dock-nested");
        dock.setHeightMode(FormDock.HeightMode.FILL);
        for (LayoutNode child : dockNode.top()) {
            dock.addTop(childRenderer.apply(child));
        }
        for (LayoutNode child : dockNode.bottom()) {
            dock.addBottom(childRenderer.apply(child));
        }
        if (!visible) visibility.hide(dock);
        if (dockNode.id() != null) {
            dock.setId(dockNode.id());
        }
        visibility.dock(dock);
        return dock;
    }
}
