package org.ipro.form.builtin;

import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.tabs.TabSheet;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.LookupService;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormDock;
import org.ipro.form.FormSaveResult;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.builder.layout.ElementNode;
import org.ipro.form.builder.layout.FieldNode;
import org.ipro.form.builder.layout.GroupNode;
import org.ipro.form.builder.layout.GroupOrientation;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.ipro.metadata.annotation.RequiredMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class LayoutVisibilityTest {
    @EntityMetadata
    public static class RequiredRecord extends BaseEntity {
        @FieldMetadata(label = "Наименование", required = RequiredMode.REQUIRED)
        String name;
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    @Test void hidingAGroupDoesNotDropItsRequiredBindingOrPermitAnInvalidSave() {
        var info = new MetadataResolver().resolve(RequiredRecord.class);
        var factory = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));
        var field = new FieldNode("name");
        var group = new GroupNode(GroupOrientation.VERTICAL, List.of(field));
        for (var content : List.of(field, group)) {
            var hidden = new ElementNode("hidden", content, false, false, null, null);
            var form = new ItemForm<RequiredRecord>(info, factory, new ItemFormLayout(List.of(hidden)));
            form.initializeNewEntity();
            form.setSaveHandler(ignored -> { throw new AssertionError("Invalid record reached save handler"); });
            assertThat(form.getBindingRegistry().getBinding("name")).isPresent();
            assertThat(form.getFormLayout().getChildren().findFirst().orElseThrow().isVisible()).isFalse();
            assertThat(form.save()).isInstanceOfSatisfying(FormSaveResult.Failure.class,
                    failure -> assertThat(failure.messages().toString()).contains("Наименование"));
        }
    }

    @Test void emptyDockRecoversEachSlotIndependentlyAndBatchesChanges() {
        var activations = new AtomicInteger();
        var visibility = new LayoutVisibility(activations::incrementAndGet);
        var top = new Div();
        var main = new Div();
        var bottom = new Div();
        var dock = new FormDock(main);
        dock.addTop(top);
        dock.addBottom(bottom);
        visibility.dock(dock);
        visibility.batch(() -> {
            for (var child : List.of(top, main, bottom)) {
                child.setVisible(false);
                visibility.refresh();
            }
        });
        assertThat(activations.get()).isOne();
        assertThat(dock.isVisible()).isFalse();
        bottom.setVisible(true);
        visibility.refresh();
        assertThat(dock.isVisible()).isTrue();
        assertThat(dock.bottomSlot().isVisible()).isTrue();
        assertThat(dock.mainSlot().isVisible()).isFalse();
        assertThat(dock.topSlot().isVisible()).isFalse();
        main.setVisible(true);
        visibility.refresh();
        assertThat(dock.mainSlot().isVisible()).isTrue();
        dock.setAreaVisible(FormDock.Area.MAIN, false);
        bottom.setVisible(false);
        visibility.refresh();
        assertThat(dock.isVisible()).isFalse();
        dock.setAreaVisible(FormDock.Area.MAIN, true);
        assertThat(dock.isVisible()).isTrue();
    }

    @Test void restoringAnInactiveTabLeavesPanelVisibilityToTabSheet() {
        var visibility = new LayoutVisibility(() -> {});
        var sheet = new TabSheet();
        var child = new Div();
        var first = new Div(child);
        var second = new Div(new Div());
        visibility.addTab(sheet, "First", first, true);
        visibility.addTab(sheet, "Second", second, true);
        var button = sheet.getTabAt(0);
        var fallback = sheet.getTabAt(1);
        visibility.tabs(sheet);
        child.setVisible(false);
        visibility.refresh();
        assertThat(button.isVisible()).isFalse();
        assertThat(first.isVisible()).isFalse();
        assertThat(sheet.getComponent(button).isVisible()).isTrue();
        assertThat(sheet.getSelectedTab()).isSameAs(fallback);
        child.setVisible(true);
        visibility.refresh();
        assertThat(button.isVisible()).isTrue();
        assertThat(first.isVisible()).isTrue();
        assertThat(sheet.getSelectedTab()).isSameAs(fallback);
    }

    @Test void splitPresenceDoesNotDependOnAWidget() {
        assertThat(LayoutVisibility.Sides.of(false, false)).isEqualTo(LayoutVisibility.Sides.NONE);
        assertThat(LayoutVisibility.Sides.of(true, false)).isEqualTo(LayoutVisibility.Sides.FIRST);
        assertThat(LayoutVisibility.Sides.of(false, true)).isEqualTo(LayoutVisibility.Sides.SECOND);
        assertThat(LayoutVisibility.Sides.of(true, true)).isEqualTo(LayoutVisibility.Sides.BOTH);
    }
}
