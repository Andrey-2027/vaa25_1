package org.ip.lg00;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.formlayout.FormLayout.ResponsiveStep;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.tabs.TabSheet;
import org.ipro.form.DialogForm;
import org.ipro.form.builtin.ItemForm;

import java.util.LinkedHashMap;
import java.util.Map;

/** Lab-only assembly. Keep the EF1 FormItems, editors, tables and their bindings. */
final class LayoutDemo {
    enum Mode {
        PLAIN(""), DOCK("Dock"), ROW("Номер и дата"), GROUPS("Две группы"),
        SIDE("Таблицы рядом"), STACK("Таблицы друг под другом");
        final String caption;
        Mode(String caption) { this.caption = caption; }
        boolean split() { return this == SIDE || this == STACK; }
    }

    private final Map<String, Component> items = new LinkedHashMap<>();

    private LayoutDemo(ItemForm<?> card) {
        for (var binding : card.getBindingRegistry().getAll()) {
            Component item = binding.getComponent().getParent().orElseThrow();
            if (!(item instanceof FormLayout.FormItem)) throw new IllegalStateException(binding.getFieldName());
            items.put(binding.getFieldName(), item);
        }
    }

    private FormLayout vertical(String... names) {
        var group = new FormLayout();
        group.addClassName("lab-vertical");
        group.setResponsiveSteps(new ResponsiveStep("0", 1, ResponsiveStep.LabelsPosition.TOP),
                new ResponsiveStep("18em", 1, ResponsiveStep.LabelsPosition.ASIDE));
        for (var name : names) {
            var item = items.remove(name);
            if (item == null) throw new IllegalStateException("Нет поля " + name);
            group.add(item);
        }
        return group;
    }

    private static Div horizontal(Component... children) {
        var row = new Div(children);
        row.addClassName("lab-horizontal");
        return row;
    }

    static void arrange(ItemForm<?> card, Mode mode) {
        var demo = new LayoutDemo(card);
        var header = card.getFormLayout();
        header.addClassName("lab-groups");
        if (mode.split()) {
            header.add(horizontal(demo.vertical("journal", "nomenclature"),
                    demo.vertical("codeSpec", "draft")), demo.vertical("comment"));
        } else if (mode == Mode.ROW) {
            header.add(horizontal(demo.vertical("number"), demo.vertical("date")),
                    demo.vertical("journal", "receivingWorkshop", "transferringWorkshop"));
        } else {
            header.add(horizontal(demo.vertical("number", "date"),
                    demo.vertical("receivingWorkshop", "transferringWorkshop")), demo.vertical("journal"));
        }
        if (!demo.items.isEmpty()) header.add(demo.vertical(demo.items.keySet().toArray(String[]::new)));
    }

    static void split(DialogForm<?> dialog, ItemForm<?> card, Mode mode, boolean longHeader) {
        var tabs = card.getChildren().flatMap(Component::getChildren)
                .filter(TabSheet.class::isInstance).map(TabSheet.class::cast).findFirst().orElseThrow();
        var sections = tabs.getParent().orElseThrow();
        if (tabs.getTabCount() != 2) throw new IllegalStateException("Ожидаются две секции спецификации");
        var first = tabs.getTabAt(0);
        var second = tabs.getTabAt(1);
        var left = tabs.getComponent(first);
        var right = tabs.getComponent(second);
        // TabSheet disables inactive content. Detach each section while selected
        // so the original ItemTable read-only policy stays in charge of its commands.
        tabs.setSelectedTab(first);
        tabs.remove(first);
        tabs.setSelectedTab(second);
        tabs.remove(second);
        card.remove(sections);
        var a = pane(first.getLabel(), left);
        var b = pane(second.getLabel(), right);
        var split = new SplitLayout(a, b, mode == Mode.SIDE
                ? SplitLayout.Orientation.HORIZONTAL : SplitLayout.Orientation.VERTICAL);
        split.addClassNames("lab-split", mode == Mode.SIDE ? "lab-side" : "lab-stack");
        split.setSplitterPosition(50);
        var dock = new LabDock(split);
        var footer = card.getFooter();
        card.getChildren().filter(c -> c != footer).toList().forEach(dock::top);
        var showA = new Checkbox(first.getLabel(), true);
        var showB = new Checkbox(second.getLabel(), true);
        var reset = new Button("Поровну", e -> split.setSplitterPosition(50));
        var controls = new Div(showA, showB, reset);
        controls.addClassName("lab-sides");
        Runnable sync = () -> {
            a.setClassName("lab-off", !showA.getValue());
            b.setClassName("lab-off", !showB.getValue());
            split.setClassName("lab-single", !showA.getValue() || !showB.getValue());
            reset.setEnabled(showA.getValue() && showB.getValue());
            showA.setEnabled(showB.getValue());
            showB.setEnabled(showA.getValue());
        };
        showA.addValueChangeListener(e -> sync.run());
        showB.addValueChangeListener(e -> sync.run());
        dock.bottom(footer, controls);
        DockDemo.mount(dialog, card, dock, longHeader);
    }

    private static Div pane(String title, Component table) {
        table.setVisible(true);
        var pane = new Div(new Span(title), table);
        pane.addClassName("lab-pane");
        return pane;
    }
}
