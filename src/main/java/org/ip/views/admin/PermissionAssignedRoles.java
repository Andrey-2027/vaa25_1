package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.listbox.ListBox;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.popover.Popover;
import com.vaadin.flow.component.popover.PopoverPosition;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import java.util.*;
import java.util.function.Consumer;
import org.ip.application.access.SubjectRef;

/** Selection is deliberately separate from leaving the current subject. */
public final class PermissionAssignedRoles extends com.vaadin.flow.component.orderedlayout.HorizontalLayout {
    private final Button toggle = new Button();
    private final TextField search = new TextField();
    private final ListBox<SubjectRef> list = new ListBox<>();
    private final Button navigate = new Button("Перейти к правам роли");
    private final Popover popup = new Popover();
    private List<SubjectRef> roles = List.of();
    public PermissionAssignedRoles(Consumer<SubjectRef> open) {
        toggle.setId("permission-roles-toggle");
        search.setId("permission-roles-search"); search.setPlaceholder("Поиск роли");
        // TextField's built-in clear button consumes Escape for non-empty input.
        // Reserve Escape for closing this navigation panel, even while searching.
        search.setAriaLabel("Поиск назначенной роли"); search.setClearButtonVisible(false);
        search.setValueChangeMode(ValueChangeMode.EAGER); search.setWidthFull();
        list.setId("permission-roles-list"); list.setItemLabelGenerator(SubjectRef::title); list.setWidthFull();
        list.getElement().setAttribute("aria-label", "Назначенные роли");
        list.getStyle().set("max-height", "16em").set("overflow", "auto");
        navigate.setId("permission-role-navigate"); navigate.setEnabled(false);
        list.addValueChangeListener(event -> navigate.setEnabled(event.getValue() != null));
        search.addValueChangeListener(event -> filter());
        navigate.addClickListener(event -> {
            var selected = list.getValue();
            if (selected != null) { popup.close(); open.accept(selected); }
        });
        var body = new VerticalLayout(search, list, navigate); body.setPadding(false);
        // Wait for the closing animation; never steal focus from an outside click or navigation.
        popup.getElement().addEventListener("closed", event -> {
            popup.close();
            toggle.getElement().executeJs("if ($0.contains(document.activeElement)) this.focus({preventScroll: true});", body.getElement());
        });
        popup.add(body); popup.setTarget(toggle); popup.setPosition(PopoverPosition.BOTTOM_START);
        popup.setModal(false); popup.setCloseOnEsc(true); popup.setCloseOnOutsideClick(true);
        popup.setOpenOnClick(true); popup.setOpenOnFocus(false); popup.setOpenOnHover(false); popup.setAutofocus(true);
        popup.setWidth("min(28em, calc(100vw - 2em))"); popup.setAriaLabel("Роли пользователя");
        add(toggle, popup);
    }
    public void roles(List<SubjectRef> values) {
        var sorted = values.stream().sorted(Comparator.comparing(SubjectRef::title)).toList();
        if (!roles.equals(sorted)) { roles = sorted; search.clear(); list.clear(); filter(); }
        toggle.setText("Роли · " + roles.size() + " ▾"); toggle.setEnabled(!roles.isEmpty());
    }
    private void filter() {
        var term = search.getValue().strip().toLowerCase(Locale.ROOT);
        var selected = list.getValue();
        var visible = roles.stream().filter(role -> role.title().toLowerCase(Locale.ROOT).contains(term)).toList();
        list.clear();
        list.setItems(visible);
        if (selected != null && visible.contains(selected)) list.setValue(selected);
    }
}
