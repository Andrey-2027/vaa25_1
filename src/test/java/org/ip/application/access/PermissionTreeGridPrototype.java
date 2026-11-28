package org.ip.application.access;

import com.vaadin.flow.component.Key;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.dependency.CssImport;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.treegrid.TreeGrid;
import java.util.*;

/** Z0 experiment only: synthetic permissions, no persistence or production workspace wiring. */
@CssImport("./styles/permission-z0-prototype.css")
public class PermissionTreeGridPrototype extends VerticalLayout {
    public record Row(String id, String title, boolean group) { }
    record Address(Row row, int operation) { }
    record State(boolean direct, boolean inherited, boolean dirty, boolean supported) {
        boolean effective() { return direct || inherited; }
        String description() {
            if (!supported) return "операция не поддерживается";
            return (direct ? (inherited ? "разрешено лично и ролью" : "разрешено лично")
                : inherited ? "разрешено ролью" : "доступа нет") + (dirty ? ", не сохранено" : "");
        }
    }
    static final String[] OPERATIONS = {"Чтение", "Создание и изменение", "Удаление"};
    final TreeGrid<Row> grid = new TreeGrid<>();
    final VerticalLayout why = new VerticalLayout();
    final Button explain = new Button("Почему");
    final Button close = new Button("Закрыть ×");
    final Button assign = new Button("Назначить лично");
    final Span explanation = new Span();
    final VerticalLayout sourceList = new VerticalLayout();
    final Span metrics = new Span();
    final Map<Address, State> states = new LinkedHashMap<>();
    final Map<Address, List<Cell>> rendered = new HashMap<>();
    final List<Row> objects = new ArrayList<>();
    Address selected;
    Address explained;
    Runnable returnFocus = explain::focus;
    int created;

    public PermissionTreeGridPrototype() {
        setSizeFull(); addClassName("permission-z0");
        var heading = new H3("З0 · TreeGrid — тестовый прототип");
        var help = new Span("Синтетические данные. Стрелки — навигация; Enter — вход в ячейку; "
            + "пробел — изменить; «Почему» — источники. Изменения не сохраняются в БД.");
        help.setId("prototype-help");
        explain.setId("prototype-why"); explain.setEnabled(false);
        explain.addClickListener(event -> openWhy(selected, explain::focus));
        grid.setId("prototype-grid"); grid.setSizeFull();
        grid.setSelectionMode(com.vaadin.flow.component.grid.Grid.SelectionMode.NONE);
        grid.addHierarchyColumn(Row::title).setHeader("Объект").setFlexGrow(1).setWidth("360px");
        for (int operation = 0; operation < OPERATIONS.length; operation++) {
            final int op = operation;
            grid.addComponentColumn(row -> row.group() ? new Span() : renderCell(row, op))
                .setHeader(OPERATIONS[op]).setWidth(op == 1 ? "170px" : "110px").setFlexGrow(0);
        }
        var tree = new com.vaadin.flow.data.provider.hierarchy.TreeData<Row>();
        var documents = new Row("documents", "Документы", true);
        var production = new Row("production", "Производство", true);
        tree.addItems(null, documents, production);
        for (int i = 0; i < 120; i++) {
            var row = new Row("object-" + i, i == 0 ? "Приёмно-сдаточные накладные"
                : "Объект " + (i + 1) + " · длинное название для проверки прокрутки", false);
            objects.add(row); tree.addItem(i < 60 ? documents : production, row);
            for (int op = 0; op < OPERATIONS.length; op++) {
                // First rows cover empty, direct, inherited, combined and unsupported states.
                states.put(new Address(row, op), new State(i % 4 == 1 || i % 4 == 3,
                    i % 4 >= 2, false, !(i == 4 && op == 2)));
            }
            if (i == 0) tree.addItem(row, new Row("api", "API v1: список", false));
        }
        var api = tree.getChildren(objects.getFirst()).getFirst();
        for (int op = 0; op < OPERATIONS.length; op++)
            states.put(new Address(api, op), new State(false, false, false, op == 0));
        grid.setTreeData(tree); grid.expand(documents, production, objects.getFirst());
        why.setId("prototype-sources"); why.addClassName("permission-z0-sources");
        why.setVisible(false); why.getElement().setAttribute("role", "region");
        why.getElement().setAttribute("aria-label", "Почему разрешён доступ");
        sourceList.addClassName("permission-z0-source-list");
        sourceList.setPadding(false);
        close.addClickListener(event -> closeWhy());
        close.addClickShortcut(Key.ESCAPE).listenOn(this);
        assign.addClickListener(event -> change(explained, true));
        why.add(new HorizontalLayout(new Span("Почему · синтетические источники"), close), sourceList, assign);
        add(heading, help, new HorizontalLayout(explain, metrics), grid, why);
        setFlexGrow(1, grid); setFlexShrink(0, heading, help, why);
        updateMetrics();
    }

    Cell renderCell(Row row, int operation) {
        var address = new Address(row, operation);
        var cell = new Cell(address);
        rendered.computeIfAbsent(address, ignored -> new ArrayList<>()).add(cell);
        created++; updateMetrics(); return cell;
    }
    void select(Address address) { selected = address; explain.setEnabled(true); }
    void activate(Address address, Runnable focus) {
        select(address);
        var state = states.get(address);
        if (!state.supported()) return;
        if (!state.direct() && state.inherited()) openWhy(address, focus);
        else change(address, !state.direct());
    }
    void change(Address address, boolean direct) {
        var prior = states.get(address);
        if (prior == null || !prior.supported()) return;
        // Synthetic baseline is deterministic; dirty clears when the original direct flag returns.
        boolean baseline = address.row().id().startsWith("object-")
            && Integer.parseInt(address.row().id().substring(7)) % 2 == 1;
        var next = new State(direct, prior.inherited(), direct != baseline, true);
        states.put(address, next);
        rendered.getOrDefault(address, List.of()).forEach(cell -> cell.setState(next));
        if (address.equals(explained)) updateExplanation();
        updateMetrics();
        // Intentionally no refreshItem/refreshAll/setItems: the browser experiment tests this path.
    }
    void openWhy(Address address, Runnable focus) {
        if (address == null) return;
        explained = address; returnFocus = focus; why.setVisible(true); updateExplanation(); close.focus();
    }
    void closeWhy() { why.setVisible(false); returnFocus.run(); }
    void updateExplanation() {
        var state = states.get(explained);
        explanation.setText(explained.row().title() + " · " + OPERATIONS[explained.operation()] + ": " + state.description());
        sourceList.removeAll(); sourceList.add(explanation);
        if (state.direct()) sourceList.add(new Span("Личное назначение"));
        // Deliberately long inherited list to exercise internal scrolling independently of the grid.
        if (state.inherited()) for (int i = 1; i <= 24; i++)
            sourceList.add(new Span("Роль прототипа " + i + " · Для всех записей, включая новые"));
        if (!state.effective()) sourceList.add(new Span("Доступа нет. Включите галку, чтобы назначить лично."));
        assign.setVisible(state.supported() && !state.direct());
    }
    void updateMetrics() {
        metrics.setText("Создано ячеек: " + created + " · Изменено: "
            + states.values().stream().filter(State::dirty).count());
    }
    final class Cell extends HorizontalLayout {
        final Checkbox checkbox = new Checkbox();
        final Span absent = new Span("—");
        Cell(Address address) {
            setPadding(false); addClassName("permission-z0-cell");
            checkbox.setId(address.row().id() + "-" + address.operation());
            checkbox.addFocusListener(event -> select(address));
            checkbox.addValueChangeListener(event -> {
                if (event.isFromClient()) {
                    activate(address, checkbox::focus);
                    setState(states.get(address));
                }
            });
            checkbox.setTooltipText(address.row().title() + " · " + OPERATIONS[address.operation()]);
            add(checkbox, absent); setState(states.get(address));
        }
        void setState(State state) {
            checkbox.setVisible(state.supported()); absent.setVisible(!state.supported());
            checkbox.setValue(state.effective());
            setClassName("inherited", state.inherited()); setClassName("dirty", state.dirty());
            setClassName("role-only", state.inherited() && !state.direct());
            checkbox.setAriaLabel(checkbox.getTooltip().getText() + ": " + state.description());
        }
    }
}
