package org.ip.lg00;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.textfield.TextField;
import org.ip.model.PrdSpec;
import org.ip.model.ReceivingDocument;
import org.ip.model.Workshop;
import org.ip.views.forms.PrdSpecItemForm;
import org.ipro.crud.GenericOwnedSectionService;
import org.ipro.crud.LookupService;
import org.ipro.form.*;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.registry.FormRegistry;
import org.ipro.form.registry.FormResolver;
import org.ipro.form.spi.FormSettingsStore;
import org.ipro.form.spi.GridViewStore;
import org.ipro.metadata.MetadataResolver;
import org.ipro.identity.IdentifiableEntity;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import java.util.List;

import static org.mockito.Mockito.*;

/** Component checks only. No Spring context, database, HTTP listener or browser. */
public final class LayoutLabCheck {
    private final MetadataResolver metadata = new MetadataResolver();
    private final LookupService lookup = mock(LookupService.class);
    private final FieldFactory fields = new FieldFactory(lookup, mock(SelectionFormAssembler.class));

    private TableSectionFactory tableFactory() {
        var beans = mock(ApplicationContext.class);
        when(beans.getBean(GridViewStore.class)).thenReturn(mock(GridViewStore.class));
        when(beans.getBean(FormSettingsStore.class)).thenReturn(mock(FormSettingsStore.class));
        when(beans.getBean(LookupService.class)).thenReturn(lookup);
        var resolver = mock(FormResolver.class);
        when(resolver.getFormRegistry()).thenReturn(new FormRegistry());
        ObjectProvider<FormResolver> provider = new ObjectProvider<>() {
            @Override public FormResolver getObject() { return resolver; }
        };
        return new TableSectionFactory(metadata, fields, beans, mock(GenericOwnedSectionService.class), provider, List.of());
    }

    private <T extends IdentifiableEntity<Long>> void check(Class<T> type, ItemForm<T> card, int tables, LabAppearance.Look look) {
        if (card.isDescriptionForm()) card.buildDescription(metadata.resolve(type), fields);
        card.setPadding(false);
        tableFactory().attachTableSections(card, type);
        var dialog = new DialogForm<Void>("LG-00");
        dialog.setHeight("600px");
        dialog.add(card);
        var bindings = List.copyOf(card.getBindingRegistry().getAll());
        var before = card.getElement().toString();
        LabAppearance.decorate(dialog, card, look, false, false, false);
        assert card.getTableSections().size() == tables : type;
        assert bindings.equals(List.copyOf(card.getBindingRegistry().getAll()));
        assert type != Workshop.class || bindings.size() == 3 : bindings.size();
        assert !card.hasClassName("explorer-preview-form");
        if (look == LabAppearance.Look.A) {
            assert before.equals(card.getElement().toString());
            assert !dialog.getElement().getThemeList().contains("form-1c");
        } else {
            assert dialog.getElement().getThemeList().contains("lg00-" + look);
            assert card.hasClassName("form-1c");
        }
        var ref = bindings.stream().map(b -> b.getComponent()).filter(EntityField.class::isInstance)
            .findFirst().orElseThrow();
        assert ref.hasClassName("lg00-reference") == (look == LabAppearance.Look.C);
        if (look == LabAppearance.Look.C) {
            var editor = ref.getChildren().flatMap(Component::getChildren).flatMap(Component::getChildren)
                .filter(TextField.class::isInstance).map(TextField.class::cast).findFirst().orElseThrow();
            assert editor.getPlaceholder() == null || editor.getPlaceholder().isEmpty();
            assert editor.getAriaLabel().isPresent();
            for (var section : card.getTableSections()) {
                assert section.getChildren().anyMatch(c -> c instanceof Grid && c.hasClassName("lg00-rows"));
            }
        }
        System.out.println("OK " + look + " " + type.getSimpleName() + " fields=" + bindings.size() + " tables=" + tables);
    }

    public static void main(String[] args) {
        if (!LayoutLabCheck.class.desiredAssertionStatus()) throw new IllegalStateException("Use -ea");
        var test = new LayoutLabCheck();
        for (var look : LabAppearance.Look.values()) {
            test.check(Workshop.class, new SimpleWorkshopForm(), 0, look);
            test.check(ReceivingDocument.class, new ItemForm<>(test.metadata.resolve(ReceivingDocument.class), test.fields), 1, look);
            test.check(PrdSpec.class, new PrdSpecItemForm(), 2, look);
        }
    }
}
