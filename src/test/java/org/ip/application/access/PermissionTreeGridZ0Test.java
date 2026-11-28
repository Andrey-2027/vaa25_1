package org.ip.application.access;

import com.vaadin.flow.component.UI;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

public class PermissionTreeGridZ0Test {
    @Test void allPrototypeStatesHaveDistinctPresentationAndGroupsHaveNoCheckboxes() {
        var previous = UI.getCurrent(); UI.setCurrent(new UI());
        try {
            var view = new PermissionTreeGridPrototype();
            for (int i = 0; i < 4; i++) {
                var cell = view.renderCell(view.objects.get(i), 0);
                assertThat(cell.checkbox.getValue()).isEqualTo(i != 0);
                assertThat(cell.hasClassName("inherited")).isEqualTo(i >= 2);
                assertThat(cell.hasClassName("role-only")).isEqualTo(i == 2);
                assertThat(cell.checkbox.getAriaLabel()).hasValueSatisfying(label ->
                    assertThat(label).contains(PermissionTreeGridPrototype.OPERATIONS[0]));
            }
            var unsupported = view.renderCell(view.objects.get(4), 2);
            assertThat(unsupported.checkbox.isVisible()).isFalse();
            assertThat(unsupported.absent.isVisible()).isTrue();
            assertThat(view.grid.getTreeData().getRootItems()).allMatch(PermissionTreeGridPrototype.Row::group);
        } finally { UI.setCurrent(previous); }
    }

    @Test void componentUpdateKeepsGridCellAndCheckboxWithoutProviderEvents() {
        var previous = UI.getCurrent(); UI.setCurrent(new UI());
        try {
            var view = new PermissionTreeGridPrototype();
            var row = view.objects.getFirst();
            var cell = view.renderCell(row, 0);
            var checkbox = cell.checkbox;
            var provider = view.grid.getDataProvider();
            var events = new java.util.concurrent.atomic.AtomicInteger();
            provider.addDataProviderListener(event -> events.incrementAndGet());
            int created = view.created;
            view.activate(new PermissionTreeGridPrototype.Address(row, 0), () -> { });
            assertThat(cell.checkbox).isSameAs(checkbox);
            assertThat(checkbox.getValue()).isTrue();
            assertThat(cell.hasClassName("dirty")).isTrue();
            assertThat(view.created).isEqualTo(created);
            assertThat(view.grid.getDataProvider()).isSameAs(provider);
            assertThat(events.get()).isZero();
            assertThat(view.why.isVisible()).isFalse();
            view.activate(new PermissionTreeGridPrototype.Address(row, 0), () -> { });
            assertThat(cell.hasClassName("dirty")).isFalse();
        } finally { UI.setCurrent(previous); }
    }

    @Test void roleClickExplainsWithoutEditingAndFocusSelectionDoesNotFollowPanel() {
        var previous = UI.getCurrent(); UI.setCurrent(new UI());
        try {
            var view = new PermissionTreeGridPrototype();
            var inherited = new PermissionTreeGridPrototype.Address(view.objects.get(2), 0);
            var other = new PermissionTreeGridPrototype.Address(view.objects.getFirst(), 0);
            var original = view.states.get(inherited);
            var focused = new java.util.concurrent.atomic.AtomicBoolean();
            view.select(inherited);
            assertThat(view.why.isVisible()).isFalse();
            view.activate(inherited, () -> focused.set(true));
            assertThat(view.why.isVisible()).isTrue();
            assertThat(view.states.get(inherited)).isEqualTo(original);
            view.select(other);
            assertThat(view.explained).isEqualTo(inherited);
            view.assign.click();
            assertThat(view.states.get(inherited).direct()).isTrue();
            assertThat(view.explanation.getText()).contains("лично и ролью");
            view.change(inherited, false);
            assertThat(view.states.get(inherited).effective()).isTrue();
            assertThat(view.states.get(inherited).dirty()).isFalse();
            view.close.click();
            assertThat(view.why.isVisible()).isFalse();
            assertThat(focused).isTrue();
        } finally { UI.setCurrent(previous); }
    }
}
