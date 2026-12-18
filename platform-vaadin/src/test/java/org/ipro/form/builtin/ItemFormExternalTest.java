package org.ipro.form.builtin;

import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.textfield.BigDecimalField;
import com.vaadin.flow.component.textfield.PasswordField;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.LookupService;
import org.ipro.form.*;
import org.ipro.form.builder.*;
import org.ipro.form.builder.FormLifecycle.*;
import org.ipro.form.builder.layout.*;
import org.ipro.form.registry.FormRegistry;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ItemFormExternalTest {
    @EntityMetadata(itemFormTitle = "Card", listFormTitle = "Cards")
    public static class Doc extends BaseEntity {
        @FieldMetadata(label = "Code") public String code;
        BigDecimal amount;
        Set<Role> roles = new HashSet<>();
        String password;
    }
    record Role(Long id, String label) { }
    private final MetadataResolver metadata = new MetadataResolver();
    private final FieldFactory fields = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));
    private <F extends ItemForm<Doc>> F build(F form) {
        form.buildDescription(metadata.resolve(Doc.class), fields); return form;
    }
    private static BigDecimalField amount(Card form) { return (BigDecimalField) form.getField("amount"); }

    @FormFor(Doc.class)
    public static class Card extends ItemForm<Doc> {
        static final AtomicInteger factories = new AtomicInteger(), queries = new AtomicInteger();
        final List<String> trace = new ArrayList<>();
        final List<State<Doc>> states = new ArrayList<>();
        int changes, writes, cleanups;
        boolean allowed = true, prepared, rowsApplied, failPrepare;
        final External<Doc, BigDecimal, BigDecimalField> amount = external("amount", ValueType.of(BigDecimal.class), () -> {
            factories.incrementAndGet(); return new BigDecimalField("Amount");
        }).bind(doc -> { trace.add("read"); assertThat(prepared).isTrue(); return doc.amount; }, (doc, value) -> {
            writes++; doc.amount = value;
        }).requiredWhen(state -> state.isNew()).access(state -> {
            queries.incrementAndGet(); trace.add("access");
            return allowed ? Access.allow("Allowed") : Access.deny("Denied");
        }).validate(value -> value != null && value.signum() < 0 ? "Positive amount required" : null);
        @Override protected ItemFormLayout layout(Layout l) { return l.of(amount.element(l), l.remainingFields()); }
        @Override protected void behavior(FormBehavior b) {
            lifecycle(b).onPrepare(opening -> {
                trace.add("prepare"); prepared = true;
                opening.own(() -> cleanups++);
                assertThat(opening.editor(amount)).isSameAs(getField("amount"));
                if (failPrepare) throw new IllegalStateException("Preparation failed");
            });
            lifecycle(b).onState(state -> {
                trace.add(state.reason().name()); states.add(state);
                if (state.reason() != Change.ACCESS_CHANGED) assertThat(isDirty()).isFalse();
                if (state.reason() == Change.SAVED) assertThat(rowsApplied).isTrue();
            });
            lifecycle(b).onChange(amount, value -> changes++);
        }
    }

    @Test void startupAndReadPlanDoNotCreateEditorsOrCallRuntimeFunctions() {
        Card.factories.set(0); Card.queries.set(0);
        var registry = new FormRegistry();
        var registrar = new ItemFormCustomizationRegistrar(registry, List.of());
        registrar.setAnnotatedForms(List.of(Card.class), metadata, new DefaultListableBeanFactory());
        registrar.afterPropertiesSet(); registrar.afterSingletonsInstantiated();
        var shell = new Card();
        var definition = shell.describeLayout(metadata.resolve(Doc.class));
        shell.validateDescriptionBehavior(definition);
        assertThat(FormReadDependencies.readPaths(Doc.class, definition)).isEmpty();
        assertThat(Card.factories).hasValue(0); assertThat(Card.queries).hasValue(0);
        assertThat(shell.trace).isEmpty(); assertThat(shell.getBindingRegistry().getAll()).isEmpty();
        assertThat(shell.getChildren()).isEmpty();
    }

    @Test void loadsAfterPreparationAndOpensCleanWithOneTypedEvent() {
        var form = build(new Card()); var doc = new Doc(); doc.setId(5L); doc.amount = BigDecimal.TEN;
        form.setEntity(doc);
        assertThat(form.trace).containsExactly("prepare", "read", "access", "OPEN_EXISTING");
        assertThat(form.states).hasSize(1);
        assertThat(form.states.getFirst().entity()).isSameAs(doc);
        assertThat(form.states.getFirst().isNew()).isFalse();
        assertThat(amount(form).getValue()).isEqualTo(BigDecimal.TEN);
        assertThat(form.changes).isZero(); assertThat(form.isDirty()).isFalse();
        assertThat(form.getBindingRegistry().getAll()).extracting(FormBinding::getFieldName).containsExactly("amount", "code");
    }

    @Test void newEntityHasTypedStateAndDynamicRequiredCustomValidationAndWriteBack() {
        var form = build(new Card()); var created = form.initializeNewEntity();
        assertThat(form.states.getFirst().reason()).isEqualTo(Change.OPEN_NEW);
        assertThat(form.states.getFirst().entity()).isSameAs(created);
        var binding = form.getBindingRegistry().getBinding("amount").orElseThrow();
        assertThat(amount(form).isRequiredIndicatorVisible()).isTrue();
        assertThat(binding.getValidationError()).contains("обязательно");
        amount(form).setValue(BigDecimal.ONE.negate());
        assertThat(binding.getValidationError()).contains("Positive amount");
        amount(form).setValue(BigDecimal.TEN);
        assertThat(binding.getValidationError()).isNull();
        assertThat(form.isDirty()).isTrue(); assertThat(form.changes).isEqualTo(2);
        assertThat(form.getEntity().amount).isEqualTo(BigDecimal.TEN);
        assertThat(form.writes).isEqualTo(1);
    }

    @Test void deniedWriterCannotBeBypassedByProgrammaticValueOrFormUnlock() {
        var form = new Card(); form.allowed = false; build(form);
        var doc = new Doc(); doc.amount = BigDecimal.ONE; form.setEntity(doc);
        amount(form).setValue(BigDecimal.TEN);
        form.setReadOnly(true); form.setReadOnly(false);
        assertThat(amount(form).isReadOnly()).isTrue();
        assertThat(amount(form).getHelperText()).isEqualTo("Denied");
        assertThat(form.getEntity().amount).isEqualTo(BigDecimal.ONE);
        assertThat(form.writes).isZero();
        form.allowed = true; form.refreshExternalAccess();
        assertThat(amount(form).isReadOnly()).isFalse();
        assertThat(form.getEntity().amount).isEqualTo(BigDecimal.TEN);
        assertThat(form.trace).filteredOn("prepare"::equals).hasSize(1);
        assertThat(form.trace).filteredOn("read"::equals).hasSize(1);
    }

    @Test void structuralReadOnlySurvivesAccessRecalculationAndSkipsWriter() {
        var form = build(new Card() {
            @Override protected void adjust(FormAdjust a) { a.element("amount").setReadOnly(true); }
        });
        var doc = new Doc(); doc.amount = BigDecimal.ONE; form.setEntity(doc);
        form.setReadOnly(true); form.setReadOnly(false); amount(form).setValue(BigDecimal.TEN);
        assertThat(form.getEntity().amount).isEqualTo(BigDecimal.ONE);
        assertThat(amount(form).isReadOnly()).isTrue(); assertThat(form.writes).isZero();
    }

    @Test void openingUsesModeInstalledByHostBeforePopulation() {
        var form = build(new Card() {
            @Override protected void behavior(FormBehavior b) {
                super.behavior(b);
                lifecycle(b).onPrepare(opening -> assertThat(opening.state().readOnly()).isTrue());
            }
        });
        form.setReadOnly(true); form.initializeNewEntity();
        assertThat(form.states).hasSize(1);
        assertThat(form.states.getFirst().readOnly()).isTrue();
        assertThat(amount(form).isReadOnly()).isTrue();
    }

    @Test void preparationRestrictionComposesWithOwnerAndFormAccess() {
        var form = build(new Card() {
            @Override protected void behavior(FormBehavior b) {
                super.behavior(b);
                lifecycle(b).onPrepare(opening -> opening.restrict(amount, Access.deny("Missing selection")));
            }
        });
        form.initializeNewEntity(); form.setReadOnly(true); form.setReadOnly(false);
        assertThat(amount(form).isReadOnly()).isTrue();
        assertThat(amount(form).getHelperText()).isEqualTo("Missing selection");
        amount(form).setValue(BigDecimal.TEN); form.getEntity(); assertThat(form.writes).isZero();
    }

    @Test void savedStateWaitsForRowsAndBaselineAndDoesNotRepeatPreparationOrChangeHandlers() {
        var form = build(new Card()); form.initializeNewEntity(); amount(form).setValue(BigDecimal.TEN);
        var saved = new Doc(); saved.setId(15L); saved.amount = new BigDecimal("20");
        int changes = form.changes;
        form.applySavedState(() -> {
            form.applyPersistedEntity(saved);
            assertThat(form.states).hasSize(1);
            form.rowsApplied = true; form.commitSnapshot();
        });
        assertThat(form.states).extracting(State::reason).containsExactly(Change.OPEN_NEW, Change.SAVED);
        assertThat(form.states.getLast().isNew()).isFalse();
        assertThat(amount(form).isRequiredIndicatorVisible()).isFalse();
        assertThat(form.changes).isEqualTo(changes);
        assertThat(form.trace).filteredOn("prepare"::equals).hasSize(1);
        assertThat(form.isDirty()).isFalse();
    }

    @Test void failedApplyDoesNotDeliverDelayedSavedEvent() {
        var form = build(new Card()); form.initializeNewEntity();
        var saved = new Doc(); saved.setId(15L);
        assertThatThrownBy(() -> form.applySavedState(() -> {
            form.applyPersistedEntity(saved); throw new IllegalStateException("Rows failed");
        })).hasMessage("Rows failed");
        form.refreshExternalAccess();
        assertThat(form.states).extracting(State::reason).containsExactly(Change.OPEN_NEW);
    }

    @Test void prepareFailureDoesNotReadOrPublishReadyAndReleasesSubscriptions() {
        var form = build(new Card()); form.failPrepare = true;
        assertThatThrownBy(form::initializeNewEntity).hasMessage("Preparation failed");
        assertThat(form.trace).containsExactly("prepare");
        assertThat(form.states).isEmpty(); assertThat(form.cleanups).isEqualTo(1);
        form.disposeOpening(); assertThat(form.cleanups).isEqualTo(1);
    }

    @Test void failedReaderOrReadyCallbackAlsoReleasesOpeningSubscriptions() {
        var badReader = new Card();
        badReader.amount.bind(doc -> { throw new IllegalStateException("Read failed"); }, (doc, value) -> {});
        build(badReader);
        assertThatThrownBy(badReader::initializeNewEntity).hasMessage("Read failed");
        assertThat(badReader.cleanups).isEqualTo(1); assertThat(badReader.states).isEmpty();
        var badState = build(new Card() {
            @Override protected void behavior(FormBehavior b) {
                super.behavior(b); lifecycle(b).onState(state -> { throw new IllegalStateException("Ready failed"); });
            }
        });
        assertThatThrownBy(badState::initializeNewEntity).hasMessage("Ready failed");
        assertThat(badState.cleanups).isEqualTo(1);
        assertThatThrownBy(badState::initializeNewEntity).hasMessageContaining("one opening");
    }

    @Test void nativeEditorErrorDoesNotDisappearOnRepeatedValidation() {
        var form = build(new Card()); form.initializeNewEntity(); amount(form).setValue(BigDecimal.ONE);
        amount(form).setErrorMessage("Bad input"); amount(form).setInvalid(true);
        var binding = form.getBindingRegistry().getBinding("amount").orElseThrow();
        assertThat(binding.getValidationError()).contains("Bad input");
        assertThat(binding.getValidationError()).contains("Bad input");
        amount(form).setInvalid(false);
        assertThat(binding.getValidationError()).isNull();
    }

    @Test void subscriptionsBelongToOpeningAndDetachIsNotDisposal() {
        var form = build(new Card()); form.initializeNewEntity();
        com.vaadin.flow.component.ComponentUtil.onComponentDetach(form);
        assertThat(form.cleanups).isZero();
        form.disposeOpening(); form.disposeOpening();
        amount(form).setValue(BigDecimal.TEN);
        assertThat(form.changes).isZero(); assertThat(form.cleanups).isEqualTo(1);
        form.getEntity(); assertThat(form.writes).isZero();
    }

    @Test void secondOpeningCannotReplaceCanonicalEntityAndInstancesHaveIndependentEditors() {
        var first = build(new Card()); var original = first.initializeNewEntity();
        var second = build(new Card()); second.initializeNewEntity();
        assertThat(first.getField("amount")).isNotSameAs(second.getField("amount"));
        assertThatThrownBy(() -> first.setEntity(new Doc())).hasMessageContaining("one opening");
        assertThat(first.peekEntity()).isSameAs(original);
    }

    @Test void descriptionRejectsCollisionsUnboundAndForeignDescriptorsAndMissingHandlers() {
        var foreign = new Card();
        List<ItemForm<Doc>> invalid = List.of(
            new Card() { @Override protected ItemFormLayout layout(Layout l) { return l.of(amount.element(l), amount.element(l)); } },
            new Card() { @Override protected ItemFormLayout layout(Layout l) { return l.of(foreign.amount.element(l)); } },
            new ItemForm<Doc>() {
                @Override protected ItemFormLayout layout(Layout l) { return l.of(external("code", ValueType.of(String.class), com.vaadin.flow.component.textfield.TextField::new).bind(d -> "", (d, v) -> {}).element(l)); }
            },
            new ItemForm<Doc>() { @Override protected ItemFormLayout layout(Layout l) { return l.of(external("missingBind", ValueType.of(String.class), com.vaadin.flow.component.textfield.TextField::new).element(l)); } }
        );
        for (var form : invalid) assertThatThrownBy(() -> form.describeLayout(metadata.resolve(Doc.class)))
            .hasMessageContaining(form.getClass().getName());
        var missing = new Card() {
            @Override protected ItemFormLayout layout(Layout l) { return l.of(l.remainingFields()); }
        };
        var definition = missing.describeLayout(metadata.resolve(Doc.class));
        assertThatThrownBy(() -> missing.validateDescriptionBehavior(definition)).hasMessageContaining("amount").hasMessageContaining("not placed");
    }

    @Test void previewSkipsRuntimeCallbacksAndUnsafeCustomFactories() {
        AtomicInteger unsafe = new AtomicInteger(), safe = new AtomicInteger();
        var form = new Card() {
            @Override protected ItemFormLayout layout(Layout l) {
                return l.of(amount.element(l), l.custom("unsafe", () -> { unsafe.incrementAndGet(); throw new AssertionError("Service call"); }),
                    l.custom("safe", () -> { safe.incrementAndGet(); return new Span("Local"); }).setPreviewSafe(true),
                    l.remainingFields(), l.queryList("unavailableQuery", "runtime-only"));
            }
        };
        // The reader itself is local and must not depend on runtime preparation in preview.
        form.amount.bind(doc -> doc.amount, (doc, value) -> doc.amount = value);
        form.enablePreviewMode(); build(form); form.initializeNewEntity();
        assertThat(form.trace).isEmpty(); assertThat(form.states).isEmpty();
        assertThat(unsafe).hasValue(0); assertThat(safe).hasValue(1);
        assertThat(amount(form).isReadOnly()).isTrue();
        form.setReadOnly(false);
        assertThat(form.isReadOnly()).isTrue();
        assertThat(((com.vaadin.flow.component.HasValue<?, ?>) form.getField("code")).isReadOnly()).isTrue();
        assertThat(form.isDirty()).isFalse();
    }

    @Test void sensitiveDraftHasEmptyBaselineAndReaderNeverExposesStoredSecret() {
        class PasswordCard extends ItemForm<Doc> {
            final External<Doc, String, PasswordField> password = external("passwordInput", ValueType.of(String.class), PasswordField::new)
                .bind(d -> "", (d, v) -> d.password = v).sensitive().requiredWhen(State::isNew)
                .validate(value -> value.startsWith("bad") ? "Bad " + value : null);
            @Override protected ItemFormLayout layout(Layout l) { return l.of(password.element(l)); }
        }
        var form = build(new PasswordCard()); form.initializeNewEntity();
        var editor = (PasswordField) form.getField("passwordInput");
        assertThat(form.getBindingRegistry().validate()).isNotEmpty();
        editor.setValue("bad-secret");
        assertThat(form.getBindingRegistry().validate()).singleElement().asString().doesNotContain("bad-secret");
        assertThat(editor.getErrorMessage()).doesNotContain("bad-secret");
        editor.setValue("draft-secret");
        assertThat(form.isDirty()).isTrue(); assertThat(form.getEntity().password).isEqualTo("draft-secret");
        // A failed save performs no apply: the draft stays intact.
        assertThat(editor.getValue()).isEqualTo("draft-secret");
        var saved = new Doc(); saved.setId(1L); saved.password = "stored-hash";
        form.applyPersistedEntity(saved);
        assertThat(editor.getValue()).isEmpty(); assertThat(form.isDirty()).isFalse();
        var bad = new PasswordCard(); bad.password.bind(d -> "stored-hash", (d, v) -> {}); build(bad);
        assertThatThrownBy(bad::initializeNewEntity).hasMessageContaining("empty value").hasMessageNotContaining("stored-hash");
    }

    @Test void collectionEditorUsesStableIdentityForIndependentDirtySnapshot() {
        class RolesCard extends ItemForm<Doc> {
            final External<Doc, Set<Role>, MultiSelectComboBox<Role>> roles = external("roles", ValueType.set(Role.class, Role::id),
                () -> new MultiSelectComboBox<Role>("Roles")).bind(d -> d.roles, (d, v) -> d.roles = new HashSet<>(v));
            @Override protected ItemFormLayout layout(Layout l) { return l.of(roles.element(l)); }
            @Override protected void behavior(FormBehavior b) { lifecycle(b).onPrepare(opening ->
                opening.editor(roles).setItems(List.of(new Role(1L, "One"), new Role(2L, "Two"))).setIdentifierProvider(Role::id)); }
        }
        var form = build(new RolesCard()); var doc = new Doc(); doc.roles.add(new Role(1L, "Loaded")); form.setEntity(doc);
        @SuppressWarnings("unchecked") var editor = (MultiSelectComboBox<Role>) form.getField("roles");
        editor.setValue(Set.of(new Role(1L, "Different instance")));
        assertThat(form.isDirty()).isFalse();
        editor.setValue(Set.of(new Role(1L, "One"), new Role(2L, "Two")));
        assertThat(form.isDirty()).isTrue();
        assertThat(form.getEntity().roles).hasSize(2);
    }

    @com.vaadin.flow.component.Tag("div")
    static class MutableSetEditor extends com.vaadin.flow.component.AbstractField<MutableSetEditor, Set<Role>> {
        MutableSetEditor() { super(new HashSet<>()); }
        @Override protected void setPresentationValue(Set<Role> values) { }
    }
    @Test void inPlaceMutableEditorChangeCannotMutateCanonicalReadOnlyCollection() {
        class MutableCard extends ItemForm<Doc> {
            final External<Doc, Set<Role>, MutableSetEditor> roles = external("roles", ValueType.set(Role.class, Role::id), MutableSetEditor::new)
                .bind(d -> d.roles, (d, value) -> d.roles = value).access(state -> Access.deny("Locked"));
            @Override protected ItemFormLayout layout(Layout l) { return l.of(roles.element(l)); }
        }
        var doc = new Doc(); doc.roles.add(new Role(1L, "One"));
        var form = build(new MutableCard()); form.setEntity(doc);
        var editor = (MutableSetEditor) form.getField("roles");
        assertThat(editor.getValue()).isNotSameAs(doc.roles);
        editor.getValue().add(new Role(2L, "Two"));
        assertThat(form.isDirty()).isTrue();
        assertThat(form.getEntity().roles).containsExactly(new Role(1L, "One"));
    }
}
