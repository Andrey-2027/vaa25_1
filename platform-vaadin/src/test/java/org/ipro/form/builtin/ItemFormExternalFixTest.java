package org.ipro.form.builtin;

import com.vaadin.flow.component.AbstractField;
import com.vaadin.flow.component.Tag;
import com.vaadin.flow.component.formlayout.FormLayout.FormItem;
import com.vaadin.flow.component.textfield.PasswordField;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.LookupService;
import org.ipro.form.FieldFactory;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.builder.*;
import org.ipro.form.builder.FormLifecycle.State;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.Layout;
import org.ipro.form.builder.layout.FormAdjust;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ItemFormExternalFixTest {
    @EntityMetadata(itemFormTitle = "Card", listFormTitle = "Cards")
    public static class Doc extends BaseEntity { }

    private final MetadataResolver metadata = new MetadataResolver();
    private final FieldFactory fields = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));

    static class Card extends ItemForm<Doc> {
        int factories, writes, reads, prepares;
        boolean required = true;
        final External<Doc, String, PasswordField> password = external("secret", ValueType.of(String.class), () -> {
            factories++; return new PasswordField("Native label");
        }).bind(doc -> { reads++; return ""; }, (doc, value) -> writes++)
            .sensitive().requiredWhen(state -> required && state.isNew())
            .validate(value -> value.startsWith("bad") ? "Rejected " + value : null);
        @Override protected ItemFormLayout layout(Layout l) { return l.of(password.element(l).setLabel("Password")); }
    }

    private <F extends ItemForm<Doc>> F build(F form) { form.buildDescription(metadata.resolve(Doc.class), fields); return form; }
    private PasswordField editor(Card form) { return (PasswordField) form.getField("secret"); }
    private String error(Card form) { return form.getBindingRegistry().getBinding("secret").orElseThrow().getValidationError(); }
    private void describe(ItemForm<Doc> form) { form.describeLayout(metadata.resolve(Doc.class)); }
    private FormItem item(Card form) {
        assertThat(editor(form).getParent()).hasValueSatisfying(parent -> assertThat(parent).isInstanceOf(FormItem.class));
        return (FormItem) editor(form).getParent().orElseThrow();
    }

    @Test void externalUsesFormItemAndOneOverriddenLabelWithoutChangingBindingIdentity() {
        var form = build(new Card()); var input = editor(form);
        assertThat(item(form).getElement().getTextRecursively()).contains("Password").doesNotContain("Native label");
        assertThat(input.getLabel()).isNullOrEmpty();
        assertThat(form.getBindingRegistry().getBinding("secret").orElseThrow().getDescriptor().label()).isEqualTo("Password");
        assertThat(form.factories).isEqualTo(1);
        assertThat(form.getBindingRegistry().getAll()).hasSize(1);
    }

    @Test void nativeLabelAndKeyFallbackBecomeExternalLabels() {
        var nativeLabel = build(new Card() {
            @Override protected ItemFormLayout layout(Layout l) { return l.of(password.element(l)); }
        });
        assertThat(item(nativeLabel).getElement().getTextRecursively()).contains("Native label");
        assertThat(editor(nativeLabel).getLabel()).isNullOrEmpty();
        // A no-HasLabel editor exercises the key fallback below.
        var plain = build(new PlainCard(false));
        assertThat(plain.getField("plain").getParent().orElseThrow()).isInstanceOf(FormItem.class);
        assertThat(plain.getFormLayout().getElement().getTextRecursively()).contains("plain");
    }

    @Tag("input")
    static class PlainEditor extends AbstractField<PlainEditor, String> {
        PlainEditor() { super(""); }
        @Override protected void setPresentationValue(String value) { }
    }
    static class PlainCard extends ItemForm<Doc> {
        final boolean override;
        final External<Doc, String, PlainEditor> plain = external("plain", ValueType.of(String.class), PlainEditor::new)
            .bind(d -> "", (d, v) -> { }).requiredWhen(State::isNew);
        PlainCard(boolean override) { this.override = override; }
        @Override protected ItemFormLayout layout(Layout l) {
            var element = plain.element(l); if (override) element.setLabel("Plain editor"); return l.of(element);
        }
    }

    @Test void editorWithoutHasLabelHasFormItemLabelAndAccessibleName() {
        var form = build(new PlainCard(true)); var input = form.getField("plain");
        assertThat(input.getParent().orElseThrow()).isInstanceOf(FormItem.class);
        assertThat(form.getFormLayout().getElement().getTextRecursively()).contains("Plain editor");
        assertThat(input.getElement().getAttribute("aria-label")).isEqualTo("Plain editor");
        form.initializeNewEntity();
        assertThat(input.getParent().orElseThrow().getElement().hasAttribute("required")).isTrue();
        assertThat(input.getElement().getAttribute("aria-required")).isEqualTo("true");
        assertThat(input.getParent().orElseThrow().getChildren().flatMap(component -> component.getChildren())
            .filter(component -> "true".equals(component.getElement().getAttribute("aria-hidden"))))
            .singleElement().satisfies(marker -> assertThat(marker.isVisible()).isTrue());
        var saved = new Doc(); saved.setId(8L); form.applyPersistedEntity(saved);
        assertThat(input.getParent().orElseThrow().getElement().hasAttribute("required")).isFalse();
        assertThat(input.getElement().getAttribute("aria-required")).isEqualTo("false");
        assertThat(input.getParent().orElseThrow().getChildren().flatMap(component -> component.getChildren())
            .filter(component -> "true".equals(component.getElement().getAttribute("aria-hidden"))))
            .singleElement().satisfies(marker -> assertThat(marker.isVisible()).isFalse());
    }

    @Test void requiredIndicatorTracksOpeningAccessRefreshAndSavedState() {
        var form = build(new Card()); form.initializeNewEntity();
        assertThat(editor(form).isRequiredIndicatorVisible()).isTrue();
        assertThat(item(form).getElement().hasAttribute("required")).isTrue();
        form.required = false; form.refreshExternalAccess();
        assertThat(editor(form).isRequiredIndicatorVisible()).isFalse();
        assertThat(item(form).getElement().hasAttribute("required")).isFalse();
        form.required = true; form.refreshExternalAccess();
        assertThat(item(form).getElement().hasAttribute("required")).isTrue();
        var saved = new Doc(); saved.setId(7L); form.applyPersistedEntity(saved);
        assertThat(item(form).getElement().hasAttribute("required")).isFalse();
        assertThat(editor(form).isRequiredIndicatorVisible()).isFalse();
    }

    @Test void sensitiveRequiredKeepsItsSafeMessageAndDoesNotRunCustomValidators() {
        var called = new AtomicInteger(); var form = new Card();
        form.password.validate(value -> { called.incrementAndGet(); return "Must not run"; });
        build(form); form.initializeNewEntity();
        assertThat(error(form)).isEqualTo("Password: обязательно для заполнения");
        assertThat(editor(form).getErrorMessage()).isEqualTo("обязательно для заполнения");
        assertThat(error(form)).isEqualTo("Password: обязательно для заполнения");
        assertThat(called).hasValue(0);
    }

    @Test void sensitiveCustomAndNativeErrorsStayMaskedAcrossRepeatedValidation() {
        var form = build(new Card()); form.initializeNewEntity(); var input = editor(form);
        input.setValue("bad-secret");
        assertThat(error(form)).isEqualTo("Password: некорректное значение");
        assertThat(error(form)).doesNotContain("bad-secret");
        assertThat(input.getErrorMessage()).isEqualTo("некорректное значение");
        input.setValue("valid"); assertThat(error(form)).isNull();
        input.setErrorMessage("Native valid secret"); input.setInvalid(true);
        assertThat(error(form)).isEqualTo("Password: некорректное значение");
        assertThat(error(form)).isEqualTo("Password: некорректное значение");
        input.setInvalid(false); assertThat(error(form)).isNull();
    }

    @Test void validatorImitatingRequiredTextIsStillMasked() {
        var form = new Card(); form.password.validate(value -> "обязательно для заполнения");
        build(form); form.initializeNewEntity(); editor(form).setValue("not-empty");
        assertThat(error(form)).isEqualTo("Password: некорректное значение");
    }

    @Test void missingExternalWithoutAnyBehaviorFailsBeforeAdjustOrEditorCreation() {
        var adjusted = new AtomicInteger();
        var form = new Card() {
            @Override protected ItemFormLayout layout(Layout l) { return l.of(l.remainingFields()); }
            @Override protected void adjust(FormAdjust a) { adjusted.incrementAndGet(); }
        };
        assertThatThrownBy(() -> describe(form)).hasMessageContaining("secret").hasMessageContaining("not placed");
        assertThat(form.factories).isZero(); assertThat(adjusted).hasValue(0);
    }

    @Test void duplicatePlacementCannotBeRepairedByAdjust() {
        var adjusted = new AtomicInteger();
        var form = new Card() {
            @Override protected ItemFormLayout layout(Layout l) {
                return l.of(l.panel("first").add(password.element(l)), l.panel("second").add(password.element(l)));
            }
            @Override protected void adjust(FormAdjust a) { adjusted.incrementAndGet(); a.element("second").remove(); }
        };
        assertThatThrownBy(() -> describe(form)).hasMessageContaining("secret").hasMessageContaining("Duplicate element id");
        assertThat(adjusted).hasValue(0); assertThat(form.factories).isZero();
    }

    @Test void foreignOrUnboundExternalCannotBeHiddenByAdjust() {
        var foreign = new Card();
        var form = new Card() {
            @Override protected ItemFormLayout layout(Layout l) { return l.of(foreign.password.element(l)); }
            @Override protected void adjust(FormAdjust a) { a.element("secret").remove(); }
        };
        assertThatThrownBy(() -> describe(form)).hasMessageContaining("secret").hasMessageContaining("another form");
        class Unbound extends ItemForm<Doc> {
            final External<Doc, String, PasswordField> field = external("unbound", ValueType.of(String.class), PasswordField::new);
            @Override protected ItemFormLayout layout(Layout l) { return l.of(field.element(l)); }
            @Override protected void adjust(FormAdjust a) { a.element("unbound").remove(); }
        }
        assertThatThrownBy(() -> describe(new Unbound())).hasMessageContaining("unbound").hasMessageContaining("bind");
    }

    @Test void previewStillRejectsMissingExternalWithoutExecutingFactories() {
        var form = new Card() {
            @Override protected ItemFormLayout layout(Layout l) { return l.of(); }
        };
        form.enablePreviewMode();
        assertThatThrownBy(() -> describe(form)).hasMessageContaining("secret").hasMessageContaining("not placed");
        assertThat(form.factories).isZero();
    }

    @Test void explicitRemovalOfExternalOrWholePanelLeavesNoBindingPoliciesOrWriter() {
        for (boolean wholePanel : new boolean[] {false, true}) {
            var form = new Card() {
                @Override protected ItemFormLayout layout(Layout l) { return l.of(l.panel("group").add(password.element(l))); }
                @Override protected void adjust(FormAdjust a) { a.element(wholePanel ? "group" : "secret").remove(); }
            };
            build(form); form.initializeNewEntity(); form.refreshExternalAccess(); form.getEntity();
            assertThat(form.getBindingRegistry().getAll()).isEmpty();
            assertThat(form.factories).isZero(); assertThat(form.reads).isZero(); assertThat(form.writes).isZero();
        }
    }

    @Test void removedExternalOnChangeFailsDescriptionWithoutCallingPrepare() {
        var form = new Card() {
            @Override protected void adjust(FormAdjust a) { a.element("secret").remove(); }
            @Override protected void behavior(FormBehavior b) {
                lifecycle(b).onPrepare(opening -> prepares++);
                lifecycle(b).onChange(password, value -> { });
            }
        };
        var definition = form.describeLayout(metadata.resolve(Doc.class));
        assertThatThrownBy(() -> form.validateDescriptionBehavior(definition)).hasMessageContaining("secret").hasMessageContaining("not placed");
        assertThat(form.prepares).isZero(); assertThat(form.factories).isZero();
    }

    @Test void removedExternalEditorAndRestrictionHaveActionableRuntimeErrors() {
        for (boolean restrict : new boolean[] {false, true}) {
            var form = build(new Card() {
                @Override protected void adjust(FormAdjust a) { a.element("secret").remove(); }
                @Override protected void behavior(FormBehavior b) { lifecycle(b).onPrepare(opening -> {
                    prepares++;
                    if (restrict) opening.restrict(password, FormLifecycle.Access.deny("Denied"));
                    else opening.editor(password);
                }); }
            });
            assertThatThrownBy(form::initializeNewEntity).hasMessageContaining("secret").hasMessageContaining("not placed");
            assertThat(form.prepares).isEqualTo(1); assertThat(form.reads).isZero(); assertThat(form.writes).isZero();
        }
    }

    @Test void previewSkipsPrepareAndRequiredButPreservesLabelAndReadOnly() {
        var form = new Card() {
            @Override protected void behavior(FormBehavior b) {
                lifecycle(b).onPrepare(opening -> { throw new AssertionError("Preview must not prepare"); });
            }
        };
        form.enablePreviewMode(); build(form); form.initializeNewEntity();
        assertThat(item(form).getElement().getTextRecursively()).contains("Password");
        assertThat(editor(form).isReadOnly()).isTrue();
        assertThat(editor(form).isRequiredIndicatorVisible()).isFalse();
        assertThat(item(form).getElement().hasAttribute("required")).isFalse();
    }
}
