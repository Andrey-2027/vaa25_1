package org.ip.lg00;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import org.ip.model.Workshop;
import org.ipro.form.CommandBar;
import org.ipro.form.DialogForm;
import org.ipro.form.SelectionForm;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.builtin.ListForm;

/** Adapters for the lab only. Move existing components once, before first paint. */
final class DockDemo {
    static void item(DialogForm<?> dialog, ItemForm<?> card, boolean longHeader) {
        boolean simple = card.getTableSections().isEmpty();
        Component center = simple ? card.getFormLayout()
                : card.getTableSections().getFirst().getParent().orElseThrow();
        var footer = card.getFooter();
        var original = card.getChildren().toList();
        var dock = new LabDock(center);
        for (var child : original) {
            if (child != center && child != footer) dock.top(child);
        }
        dock.bottom(footer);
        if (!simple) {
            var table = card.getTableSections().getFirst();
            var grid = table.getChildren().filter(Grid.class::isInstance)
                    .map(c -> (Grid<?>) c).findFirst().orElseThrow();
            dock.bottom(selectionBar(grid));
        }
        mount(dialog, card, dock, longHeader);
    }

    static void list(DialogForm<Void> dialog, ListForm<Workshop, Long> list, boolean longHeader) {
        list.setReadOnly(true);
        list.addClassName("dock-workshops");
        list.setPadding(false);
        dialog.add(list);
        // Keep the existing master/detail split intact, including its selection listeners.
        Component center = list.getFilterGrid();
        while (center.getParent().orElseThrow() != list) center = center.getParent().orElseThrow();
        var dock = new LabDock(center);
        list.getChildren().toList().forEach(dock::top);
        dock.bottom(selectionBar(list.getGrid()));
        mount(dialog, list, dock, longHeader);
    }

    static void selection(SelectionForm<Workshop> dialog, boolean longHeader) {
        var body = dialog.getBody();
        var dock = new LabDock(dialog.getFilterGrid());
        body.getChildren().toList().forEach(dock::top);
        // Keep the existing menu and its handlers without reserving a full toolbar above the grid.
        var commands = CommandBar.forForm(dialog);
        commands.setWidth(null);
        dialog.getFooterStart().add(commands);
        dock.bottom(new Span("Двойной щелчок по строке подтверждает выбор"));
        mount(dialog, body, dock, longHeader);
    }

    private static Div selectionBar(Grid<?> grid) {
        var label = new Span("Строка не выбрана");
        var clear = new Button("Снять выделение", e -> grid.deselectAll());
        clear.setEnabled(false);
        grid.addSelectionListener(event -> {
            int count = event.getAllSelectedItems().size();
            label.setText(count == 0 ? "Строка не выбрана" : "Выбрано строк · " + count);
            clear.setEnabled(count > 0);
        });
        var bar = new Div(label, clear);
        bar.addClassName("dock-status");
        return bar;
    }

    static void mount(DialogForm<?> dialog, VerticalLayout host, LabDock dock, boolean longHeader) {
        if (longHeader) {
            for (int i = 1; i <= 8; i++) dock.top(new Span("Дополнительная строка шапки " + i));
        }
        host.addClassNames("dock-host", "form-1c");
        host.add(dock);
        if (dialog.getHeight() == null || "auto".equals(dialog.getHeight())) {
            dock.addClassName("dock-auto");
            host.setHeight("auto");
        } else {
            host.setHeightFull();
        }
        dialog.getElement().getThemeList().add("lg00-dock-dialog");
        var tools = new Div();
        tools.addClassNames("dock-tools", "form-1c");
        for (var area : LabDock.Area.values()) {
            if (area == LabDock.Area.TOP && dialog instanceof SelectionForm<?> && !longHeader) continue;
            if (area == LabDock.Area.BOTTOM && host instanceof ItemForm<?> item
                    && item.getTableSections().isEmpty() && !item.getFooter().isVisible()) continue;
            String name = area.name().toLowerCase(java.util.Locale.ROOT);
            var toggle = new Checkbox(name, true);
            toggle.setId("dock-toggle-" + name);
            toggle.addValueChangeListener(e -> dock.show(area, e.getValue()));
            tools.add(toggle);
        }
        var marks = new Checkbox("Границы");
        marks.setId("dock-marks");
        marks.addValueChangeListener(e -> dock.setClassName("dock-marks", e.getValue()));
        tools.add(marks);
        dialog.getHeader().addComponentAsFirst(tools);
    }
}
