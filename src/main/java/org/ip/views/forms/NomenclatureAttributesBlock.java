package org.ip.views.forms;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import org.ip.model.AttributeType;
import org.ip.model.NomSklAttribute;
import org.ip.model.Nomenclature;
import org.ip.service.NomSklAttributeService;
import org.ipro.crud.EntityLookup;
import org.ipro.form.DialogForm;
import org.ipro.form.LookupComboHelper;
import org.ipro.form.builder.FormLifecycle.Change;
import org.ipro.form.builder.FormLifecycle.State;
import java.util.List;
import java.util.Objects;

/** Настройка схемы атрибутов: bind/unbind пишут сразу, без участия в payload шапки. */
final class NomenclatureAttributesBlock extends VerticalLayout {
    private final NomSklAttributeService bindings;
    private final EntityLookup lookup;
    private final boolean preview;
    private final Grid<NomSklAttribute> grid = new Grid<>();
    private final Button bind = new Button("Привязать атрибут", VaadinIcon.PLUS.create());
    private final Button unbind = new Button("Отвязать", VaadinIcon.UNLINK.create());
    private Nomenclature current;
    private boolean readOnly = true, disposed;
    private DialogForm<Boolean> activeDialog;

    NomenclatureAttributesBlock(NomSklAttributeService bindings, EntityLookup lookup) {
        this(bindings, lookup, false);
    }
    private NomenclatureAttributesBlock(NomSklAttributeService bindings, EntityLookup lookup, boolean preview) {
        this.preview = preview;
        this.bindings = preview ? null : Objects.requireNonNull(bindings);
        this.lookup = preview ? null : Objects.requireNonNull(lookup);
        grid.setId("attribute-bindings");
        grid.addColumn(row -> row.getAttrType() != null ? row.getAttrType().getCode() : "")
            .setHeader("Код").setWidth("140px");
        grid.addColumn(row -> row.getAttrType() != null ? row.getAttrType().getDisplayName() : "")
            .setHeader("Атрибут КСУ").setFlexGrow(1);
        grid.addComponentColumn(row -> {
            var required = new Checkbox("Обязателен");
            required.setValue(row.isRequired()); required.setEnabled(false);
            return required;
        }).setHeader("Обязателен").setWidth("140px");
        grid.setWidthFull(); grid.setHeight("200px"); grid.setVisible(false);
        grid.asSingleSelect().addValueChangeListener(event -> updateButtons());
        bind.addThemeVariants(ButtonVariant.LUMO_SMALL);
        unbind.addThemeVariants(ButtonVariant.LUMO_SMALL);
        bind.addClickListener(event -> openBindDialog());
        unbind.addClickListener(event -> unbindSelected());
        var toolbar = new HorizontalLayout(bind, unbind);
        toolbar.setVisible(!preview);
        add(new H4("Атрибуты КСУ"), toolbar, grid);
        if (preview) add(new Span("Привязки атрибутов КСУ доступны после первого сохранения. В предпросмотре не загружаются."));
        setPadding(false); setSpacing(true); setWidthFull(); updateButtons();
    }
    static NomenclatureAttributesBlock preview() { return new NomenclatureAttributesBlock(null, null, true); }

    void state(State<Nomenclature> state) {
        if (preview || disposed) return;
        current = state.entity(); readOnly = state.readOnly();
        // Смена доступа не является поводом перечитывать данные или справочник типов.
        if (state.reason() != Change.ACCESS_CHANGED) refresh();
        updateButtons();
    }
    private boolean editable() { return !preview && !disposed && !readOnly && current != null && current.getId() != null; }
    private void updateButtons() {
        bind.setEnabled(editable());
        unbind.setEnabled(editable() && grid.asSingleSelect().getValue() != null);
        if (activeDialog != null) activeDialog.setOkEnabled(editable());
    }
    private void refresh() {
        grid.asSingleSelect().clear();
        if (preview || current == null || current.getId() == null) {
            grid.setItems(List.of()); grid.setVisible(false);
        } else {
            grid.setItems(bindings.findByNomenclature(current)); grid.setVisible(true);
        }
        updateButtons();
    }
    private void unbindSelected() {
        var selected = grid.asSingleSelect().getValue();
        if (!editable() || selected == null) return;
        try { bindings.unbind(selected.getId()); refresh(); }
        catch (RuntimeException error) { showError(error.getMessage()); }
    }
    private void openBindDialog() {
        if (!editable()) return;
        if (activeDialog != null && activeDialog.isOpened()) return;
        List<AttributeType> available;
        try {
            available = lookup.search(AttributeType.class, List.of("code", "name"), "", LookupComboHelper.DICTIONARY_LIMIT);
        } catch (RuntimeException error) { showError(error.getMessage()); return; }
        Nomenclature target = current;
        var dialog = new DialogForm<Boolean>("Привязать атрибут КСУ — " + target.getDisplayName());
        var types = new Grid<AttributeType>(AttributeType.class, false);
        types.setSelectionMode(Grid.SelectionMode.SINGLE);
        types.setId("attribute-types");
        types.addColumn(AttributeType::getCode).setHeader("Код").setWidth("140px");
        types.addColumn(AttributeType::getDisplayName).setHeader("Атрибут").setFlexGrow(1);
        types.addColumn(type -> type.getValueType() != null ? type.getValueType().getLabel() : "")
            .setHeader("Тип значения").setWidth("160px");
        types.setItems(available); types.setHeight("240px");
        var required = new Checkbox("Обязателен в документе");
        dialog.add(new VerticalLayout(types, required));
        dialog.withOk("Привязать", () -> {
            // Повторная проверка нужна и при прямом ok()/Enter после смены read-only.
            if (!editable() || !Objects.equals(target.getId(), current.getId())) {
                dialog.setHint("Привязка недоступна в текущем состоянии карточки"); return null;
            }
            var selected = types.asSingleSelect().getValue();
            if (selected == null) { dialog.setHint("Выберите атрибут."); return null; }
            try { bindings.bind(target, selected, required.getValue()); return Boolean.TRUE; }
            catch (RuntimeException error) { dialog.setHint(error.getMessage()); return null; }
        }).onResult(ignored -> refresh());
        dialog.addOpenedChangeListener(event -> { if (!event.isOpened() && activeDialog == dialog) activeDialog = null; });
        activeDialog = dialog;
        dialog.open();
    }
    void dispose() {
        disposed = true;
        if (activeDialog != null) activeDialog.close();
        updateButtons();
    }
    private static void showError(String message) {
        Notification.show(message, 5000, Notification.Position.MIDDLE).addThemeVariants(NotificationVariant.LUMO_ERROR);
    }
}
