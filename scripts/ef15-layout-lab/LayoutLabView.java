package org.ip.lg00;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.*;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.router.*;
import jakarta.annotation.security.PermitAll;
import org.ip.model.PrdSpec;
import org.ip.model.ReceivingDocument;
import org.ip.model.Workshop;
import org.ip.views.preferences.LabDensity;
import org.ip.lg00.LayoutDemo.Mode;
import org.ipro.form.DialogForm;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.registry.FormResolver;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.coordinator.FormNavigator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Separate JVM/classpath only. All three looks go through the standard EF1 dialog path. */
@Route("test/layout-lab")
@PageTitle("LG-00 · Сравнение карточек")
@PermitAll
public class LayoutLabView extends VerticalLayout implements BeforeEnterObserver {
    enum Sample {
        RECEIPT("Накладная", ReceivingDocument.class),
        WORKSHOP("Цех · три поля", Workshop.class),
        SPEC("Спецификация", PrdSpec.class);

        final String caption;
        final Class<?> type;
        Sample(String caption, Class<?> type) { this.caption = caption; this.type = type; }

        void open(FormNavigator navigator, LabData.Records ids, Runnable saved) {
            switch (this) {
                case RECEIPT -> navigator.openItemForm(ReceivingDocument.class, null, ids.receipt(), it -> saved.run(), Map.of());
                case WORKSHOP -> navigator.openItemForm(Workshop.class, SimpleWorkshopForm.VARIANT, ids.workshop(), it -> saved.run(), Map.of());
                case SPEC -> navigator.openItemForm(PrdSpec.class, null, ids.spec(), it -> saved.run(), Map.of());
            }
        }
    }

    private final FormNavigator navigator;
    private final LabData data;
    private final FormResolver resolver;
    private final SelectionFormAssembler selections;
    private final Checkbox longHeader = new Checkbox("Длинная шапка");
    private final Select<Sample> sample = new Select<>();
    private final Select<String> size = new Select<>();
    private final Select<String> height = new Select<>();
    private final Checkbox compact = new Checkbox("Компактный режим");
    private final Checkbox narrow = new Checkbox("C · боковые отступы 12 px вместо 16");
    private final Checkbox heading = new Checkbox("C · заголовок единственной секции");
    private final Div history = new Div();
    private final Span status = new Span();
    private final List<Button> modes = new ArrayList<>();
    private int sequence;

    public LayoutLabView(FormNavigator navigator, LabData data, FormResolver resolver, SelectionFormAssembler selections) {
        this.resolver = resolver;
        this.selections = selections;
        this.navigator = navigator;
        this.data = data;
        addClassName("lg00-page");
        setWidthFull();
        getStyle().set("max-width","960px").set("margin","0 auto");
        add(new H2("Сравнение карточек"), new Span("LG-00  /  Локальная H2  /  Одна запись для всех трёх вариантов"));
        sample.setLabel("Форма");
        sample.setItems(Sample.values());
        sample.setItemLabelGenerator(v -> v.caption);
        sample.setValue(Sample.RECEIPT);
        size.setLabel("Ширина диалога");
        size.setItems("800 px", "540 px", "1000 px");
        size.setValue("800 px");
        height.setLabel("Высота диалога");
        height.setItems("Штатная", "По содержимому", "600 px", "380 px");
        height.setValue("Штатная");
        narrow.setValue(true);
        add(row(sample, size, height, compact), row(narrow, heading));
        var actions = row();
        for (var look : LabAppearance.Look.values()) {
            var button = new Button(look.caption, event -> open(look));
            button.setId("lg00-" + look.name());
            modes.add(button);
            actions.add(button);
        }
        status.getElement().setAttribute("role", "status");
        history.setWidthFull();
        add(actions, new Span("Откройте вариант, затем закройте его через Esc или ×. Для чистого сравнения отменяйте правки."),
            new H4("LG-00.4 · Dock"),
            new Span("Выберите пример. В заголовке окна можно скрывать области и показывать их границы."),
            row(demo("receipt", "Накладная", () -> openItem(Sample.RECEIPT, LabAppearance.Look.C, Mode.DOCK)),
                demo("workshop", "Цех", () -> openItem(Sample.WORKSHOP, LabAppearance.Look.C, Mode.DOCK)),
                demo("list", "Список цехов", () -> openGrid(false)),
                demo("selection", "Выбор цеха", () -> openGrid(true)), longHeader),
            new H4("LG-00.4 · Группы и разделители"),
            row(new Span("Накладная"), example(Mode.ROW), example(Mode.GROUPS)),
            row(new Span("Спецификация"), example(Mode.SIDE), example(Mode.STACK)),
            status, new H4("Замеры карточек при открытии"), history);
        addAttachListener(e -> LabAppearance.install(e.getUI()));
        addDetachListener(e -> LabAppearance.restore(e.getUI()));
    }

    private Button example(Mode mode) {
        return demo(mode.name().toLowerCase(java.util.Locale.ROOT), mode.caption, () -> experiment(mode));
    }

    private void experiment(Mode mode) {
        openItem(mode.split() ? Sample.SPEC : Sample.RECEIPT, LabAppearance.Look.C, mode);
    }

    private Button demo(String id, String title, Runnable action) {
        var button = new Button(title, e -> action.run());
        button.setId("dock-" + id);
        return button;
    }

    private void dimensions(DialogForm<?> dialog) {
        dialog.setWidth(size.getValue().replace(" ", ""));
        if (height.getValue().endsWith(" px")) dialog.setHeight(height.getValue().replace(" ", ""));
        if ("По содержимому".equals(height.getValue())) dialog.setHeight(null);
    }

    private void openGrid(boolean selection) {
        LabDensity.apply(getUI().orElseThrow(), compact.getValue());
        DialogForm<?> dialog;
        if (selection) {
            var chooser = selections.assemble(Workshop.class, w -> status.setText("Выбран цех · " + w.getName()));
            dimensions(chooser);
            DockDemo.selection(chooser, longHeader.getValue());
            dialog = chooser;
        } else {
            var list = resolver.<Workshop, Long>resolveListForm(Workshop.class, null, Map.of());
            var window = new DialogForm<Void>("Цеха · список").withoutFooter();
            dimensions(window);
            DockDemo.list(window, list, longHeader.getValue());
            dialog = window;
        }
        dialog.getElement().getThemeList().add("lg00-C");
        if (compact.getValue()) dialog.getElement().getThemeList().add("lg00-small");
        if (narrow.getValue()) dialog.getElement().getThemeList().add("lg00-narrow");
        dialog.open();
    }

    private static Div row(Component... parts) {
        Div div = new Div(parts);
        div.getStyle().set("display","flex").set("gap","12px").set("flex-wrap","wrap").set("align-items","center");
        return div;
    }

    @Override public void beforeEnter(BeforeEnterEvent event) {
        var query = event.getLocation().getQueryParameters();
        var look = LabAppearance.Look.parse(query.getSingleParameter("look").orElse("C"));
        var form = query.getSingleParameter("form").orElse("receipt");
        for (Sample value : Sample.values()) if (value.name().equalsIgnoreCase(form)) sample.setValue(value);
        compact.setValue("small".equals(query.getSingleParameter("density").orElse("medium")));
        for (Button button : modes) button.removeThemeVariants(ButtonVariant.LUMO_PRIMARY);
        modes.get(look.ordinal()).addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        var demo = query.getSingleParameter("demo").orElse("");
        for (var mode : List.of(Mode.ROW, Mode.GROUPS, Mode.SIDE, Mode.STACK)) {
            if (mode.name().equalsIgnoreCase(demo)) {
                event.getUI().beforeClientResponse(this, ignored -> experiment(mode));
                return;
            }
        }
        if ("1".equals(query.getSingleParameter("open").orElse("")))
            event.getUI().beforeClientResponse(this, ignored -> open(look));
    }

    private void open(LabAppearance.Look look) {
        openItem(sample.getValue(), look, Mode.PLAIN);
    }

    private void openItem(Sample which, LabAppearance.Look look, Mode mode) {
        UI ui = getUI().orElseThrow();
        var original = ui.getChildren().filter(DialogForm.class::isInstance).toList();
        LabDensity.apply(ui, compact.getValue());
        which.open(navigator, data.records(), () -> status.setText(
            "Изменения записаны в H2. Следующее открытие покажет сохранённые значения."));
        // Flow queues attachment of an automatically managed dialog before the response.
        ui.beforeClientResponse(this, ignored -> styleOpenedCard(ui, original, which, look, mode));
    }

    private void styleOpenedCard(UI ui, List<Component> original, Sample which, LabAppearance.Look look, Mode mode) {
        for (Component child : ui.getChildren().toList()) {
            if (!(child instanceof DialogForm<?> dialog) || original.contains(child)) continue;
            for (Component root : dialog.getBody().getChildren().toList()) {
                if (!(root instanceof ItemForm<?> card) || card.getEntityClass() != which.type) continue;
                dimensions(dialog);
                if (mode.split() && "Штатная".equals(height.getValue())) dialog.setHeight("600px");
                String title = ++sequence + " · " + which.caption + " · " + look.caption
                    + (mode == Mode.PLAIN ? "" : " · " + mode.caption)
                    + (compact.getValue() ? " · компактный" : " · обычный")
                    + " · " + size.getValue() + " × " + height.getValue()
                    + (look == LabAppearance.Look.C ? (narrow.getValue() ? " · 12 px" : " · 16 px")
                        + (heading.getValue() ? " · с заголовком" : "") : "");
                status.setText(title);
                LabAppearance.decorate(dialog, card, look, compact.getValue(), narrow.getValue(), heading.getValue());
                if (mode != Mode.PLAIN && mode != Mode.DOCK) LayoutDemo.arrange(card, mode);
                if (mode.split()) LayoutDemo.split(dialog, card, mode, longHeader.getValue());
                else if (mode != Mode.PLAIN) DockDemo.item(dialog, card, longHeader.getValue());
                LabAppearance.measure(dialog, card, addMeasurement(title));
                return;
            }
        }
        status.setText("Карточка не открылась. Проверьте права, вариант формы и режим DIALOG.");
    }

    private Consumer<String> addMeasurement(String title) {
        var output = new Pre("Ожидается замер в браузере…");
        output.getStyle().set("white-space","pre-wrap").set("overflow-wrap","anywhere").set("font-size","13px");
        var caption = new Span(title);
        caption.getStyle().set("font-weight", "600");
        Div entry = new Div(caption, output);
        entry.getStyle().set("border-top","1px solid var(--lumo-contrast-20pct)").set("padding","8px 0");
        history.addComponentAsFirst(entry);
        if (history.getComponentCount() > 12) history.remove(history.getComponentAt(12));
        return output::setText;
    }
}
