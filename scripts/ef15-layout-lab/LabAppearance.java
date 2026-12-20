package org.ip.lg00;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.textfield.TextField;
import org.ipro.form.DialogForm;
import org.ipro.form.EntityField;
import org.ipro.form.builtin.ItemForm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Consumer;

final class LabAppearance {
    enum Look {
        A("A · Исходная"), B("B · Стиль Explorer"), C("C · По образцу 1С");
        final String caption;
        Look(String caption) { this.caption = caption; }
        static Look parse(String name) {
            for (Look look : values()) if (look.name().equalsIgnoreCase(name)) return look;
            return C;
        }
    }

    private static String resource(String name) {
        try (var stream = Objects.requireNonNull(LabAppearance.class.getResourceAsStream("/" + name), name)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static void install(UI ui) {
        ui.getPage().executeJs("""
            if (!document.getElementById('lg00-css')) {
              const tag = document.createElement('style');
              tag.id = 'lg00-css';
              tag.textContent = $0;
              document.head.append(tag);
              const style = document.documentElement.style;
              window.lg00Density = [...style].filter(k => k.startsWith('--lumo-') || k.startsWith('--vaadin-'))
                .map(k => [k, style.getPropertyValue(k), style.getPropertyPriority(k)]);
            }
            """, resource("layout-lab.css"));
    }

    static void restore(UI ui) {
        org.ip.views.preferences.LabDensity.apply(ui, false);
        ui.getPage().executeJs("""
            document.getElementById('lg00-css')?.remove();
            for (const [k,v,p] of window.lg00Density || []) document.documentElement.style.setProperty(k,v,p);
            delete window.lg00Density;
            """);
    }

    static void decorate(DialogForm<?> dialog, ItemForm<?> card, Look look,
                         boolean compact, boolean narrow, boolean heading) {
        if (look == Look.A) return;
        // Never apply explorer-preview-form: that selector hides commands and fixes the grid height.
        dialog.getElement().getThemeList().add("form-1c");
        dialog.getElement().getThemeList().add("lg00-" + look.name());
        card.addClassNames("form-1c", "lg00-card", "lg00-" + look.name());
        card.getFormLayout().addClassName("lg00-header");
        if (look == Look.B) return;
        if (compact) card.addClassName("lg00-compact");
        if (narrow) dialog.getElement().getThemeList().add("lg00-narrow");

        for (var binding : card.getBindingRegistry().getAll()) {
            var component = binding.getComponent();
            component.getElement().setAttribute("data-lg-field", binding.getFieldName());
            if (component instanceof EntityField<?> ref) {
                ref.addClassName("lg00-reference");
                ref.setInputWidth("100%");
                // Only the main input, never a search field in a nested selector.
                ref.getChildren().flatMap(Component::getChildren).flatMap(Component::getChildren)
                    .filter(TextField.class::isInstance).map(TextField.class::cast)
                    .findFirst().ifPresent(input -> input.setPlaceholder(""));
            }
        }
        if (!card.getTableSections().isEmpty()) {
            if (dialog.getHeight() == null || "auto".equals(dialog.getHeight())) card.setHeight("auto");
            else card.setHeightFull();
            card.setFlexGrow(0, card.getFormLayout());
            for (var table : card.getTableSections()) {
                table.addClassName("lg00-table");
                table.getChildren().filter(Grid.class::isInstance)
                    .forEach(grid -> grid.addClassName("lg00-rows"));
                if (!heading && card.getTableSections().size() == 1) {
                    table.getParent().ifPresent(parent -> parent.getChildren()
                        .filter(H4.class::isInstance).forEach(h -> h.addClassName("lg00-section-heading")));
                }
            }
        } else {
            card.setHeight(null);
        }
    }

    static void measure(DialogForm<?> dialog, ItemForm<?> card, Consumer<String> output) {
        card.getElement().executeJs(resource("measure.js"), dialog.getElement(), card.getFormLayout().getElement())
            .then(String.class, output::accept);
    }
}
