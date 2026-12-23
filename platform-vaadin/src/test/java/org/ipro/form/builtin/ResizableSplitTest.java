package org.ipro.form.builtin;

import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.textfield.TextField;
import org.ipro.form.builder.layout.GroupOrientation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.ipro.form.builtin.LayoutVisibility.Sides.*;
import static org.ipro.form.builtin.ResizableSplit.Reflow.CARD;
import static org.ipro.form.builtin.ResizableSplit.Reflow.MINIMUMS_ONLY;
import static org.ipro.form.builder.layout.GroupOrientation.HORIZONTAL;
import static org.ipro.form.builder.layout.GroupOrientation.VERTICAL;

class ResizableSplitTest {
    @Test
    void rejectedConfigurationDoesNotMoveChildren() {
        var a = new Div();
        var b = new Div();
        var owner = new Div(a, b);
        for (int position : new int[]{9, 91}) {
            assertThatIllegalArgumentException().isThrownBy(() ->
                    new ResizableSplit(HORIZONTAL, position, null, CARD, a, b));
        }
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ResizableSplit(HORIZONTAL, 50, null, CARD, a, a));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ResizableSplit(VERTICAL, 50, "auto", MINIMUMS_ONLY, a, b));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ResizableSplit(HORIZONTAL, 50, " ", CARD, a, b));
        assertThat(owner.getChildren()).containsExactly(a, b);
    }

    @Test
    void sideTransitionsPreservePanesAndDraftAcrossBothOrientations() {
        for (GroupOrientation orientation : GroupOrientation.values()) {
            for (int position : new int[]{10, 35, 50, 55, 90}) {
                var a = new TextField();
                a.setValue("Черновик");
                var b = new Div();
                var split = new ResizableSplit(orientation, position, "100%", MINIMUMS_ONLY, a, b);
                var first = a.getParent().orElseThrow();
                var second = b.getParent().orElseThrow();
                for (var state : new LayoutVisibility.Sides[]{BOTH, FIRST, NONE, SECOND, BOTH, SECOND, NONE, FIRST, BOTH}) {
                    split.setSides(state);
                    split.setSides(state);
                    assertThat(split.isVisible()).isEqualTo(state != NONE);
                    assertThat(first.isVisible()).isEqualTo(state == BOTH || state == FIRST);
                    assertThat(second.isVisible()).isEqualTo(state == BOTH || state == SECOND);
                    assertThat(a.getParent()).containsSame(first);
                    assertThat(b.getParent()).containsSame(second);
                    assertThat(a.getValue()).isEqualTo("Черновик");
                }
            }
        }
    }

    @Test
    void explicitVisibilityAndAvailabilityAreIndependent() {
        var split = new ResizableSplit(HORIZONTAL, 50, null, CARD, new Div(), new Div());
        split.setVisible(false);
        split.setSides(FIRST);
        assertThat(split.isVisible()).isFalse();
        split.setSides(NONE);
        split.setVisible(true);
        assertThat(split.isVisible()).isFalse();
        split.setSides(BOTH);
        assertThat(split.isVisible()).isTrue();
    }
}
