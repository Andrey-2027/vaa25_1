package org.ip.lg00;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.TabSheet;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.PermitAll;
import org.ip.views.preferences.LabDensity;
import org.ipro.form.FormDock;
import org.ipro.form.builtin.SplitSample;
import java.util.stream.IntStream;

/** Isolated LG-05 fixture. Deliberately outside the application source roots. */
@Route("test/lg05")
@PermitAll
public class SplitCheckView extends VerticalLayout {
    private final Div host = new Div();
    private final Checkbox first = new Checkbox("Первая", true);
    private final Checkbox second = new Checkbox("Вторая", true);
    private SplitSample sample;

    public SplitCheckView() {
        host.setId("host");
        host.setWidth("960px");
        host.setMaxWidth("100%");
        host.getStyle().set("box-sizing", "border-box");
        var controls = new Div();
        controls.getStyle().set("display","flex").set("gap","10px").set("flex-wrap","wrap");
        controls.add(new Button("Рядом", e -> open("card", 35)),
                new Button("Друг под другом", e -> open("vertical", 55)),
                new Button("Автовысота", e -> open("auto", 50)),
                new Button("Детали", e -> open("detail", 50)),
                new Button("10%", e -> open("card", 10)),
                new Button("90%", e -> open("card", 90)), first, second,
                new Button("Переподключить", e -> {
                    var current = host.getComponentAt(0);
                    host.removeAll();
                    e.getSource().getUI().orElseThrow().getPage().executeJs("return true")
                            .then(Boolean.class, ignored -> host.add(current));
                }));
        var compact = new Checkbox("Компактно");
        compact.addValueChangeListener(e -> LabDensity.apply(getUI().orElseThrow(), e.getValue()));
        controls.add(compact);
        first.addValueChangeListener(e -> update());
        second.addValueChangeListener(e -> update());
        add(new H3("Спецификация · проверка разделителя"), controls, host);
        open("card", 35);
    }

    private void update() { sample.sides(first.getValue(), second.getValue()); }

    private void open(String mode, int percent) {
        host.removeAll();
        boolean vertical = mode.equals("vertical");
        boolean auto = mode.equals("auto");
        boolean detail = mode.equals("detail");
        var a = pane(true, auto);
        var b = pane(false, auto);
        sample = new SplitSample(vertical, !detail, percent,
                auto ? null : detail ? "100%" : "480px", a, b);
        sample.setId("sample");
        if (detail) {
            sample.setHeightFull();
            var dock = new FormDock(sample);
            dock.setHeight("480px");
            host.add(dock);
        } else host.add(sample);
        update();
    }

    private static VerticalLayout pane(boolean first, boolean auto) {
        String[] names = first ? new String[]{"Втулка", "Фланец", "Кольцо", "Вал"}
                : new String[]{"Сборка", "Контроль", "Упаковка", "Маркировка"};
        var layout = new VerticalLayout();
        layout.setSpacing(false);
        layout.setPadding(false);
        layout.getStyle().set("gap","4px").set("padding","4px").set("box-sizing","border-box");
        var grid = new Grid<Integer>();
        grid.addColumn(i -> names[(i-1)%4] + " " + i).setHeader(first ? "Компонент" : "Операция");
        grid.addColumn(i -> i * 2).setHeader(first ? "Кол-во" : "Мин").setWidth("80px").setFlexGrow(0);
        grid.setItems(IntStream.rangeClosed(1,80).boxed().toList());
        if (first) {
            var field = new TextField();
            field.setPlaceholder("Комментарий");
            field.setId("draft");
            field.setWidthFull();
            layout.add(field);
        } else {
            var tabs = new TabSheet();
            tabs.setWidthFull();
            tabs.add("План", new Span("Плановые операции"));
            var filter = new Checkbox("Только сборка");
            filter.addValueChangeListener(e -> grid.setItems(IntStream.rangeClosed(1, 80)
                    .filter(i -> !e.getValue() || (i - 1) % names.length == 0).boxed().toList()));
            tabs.add("Факт", filter);
            tabs.getElement().getThemeList().add("no-padding");
            layout.add(tabs);
        }
        layout.add(grid);
        if (auto) grid.setHeight("220px");
        else {
            layout.setHeightFull();
            grid.setMinHeight("100px");
            layout.setMinHeight(first ? "156px" : "194px");
            layout.expand(grid);
        }
        return layout;
    }
}
