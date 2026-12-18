package org.ip.views.forms;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.textfield.TextField;
import org.ip.model.AttributeType;
import org.ip.model.AttributeValueType;
import org.ip.model.NomSklAttribute;
import org.ip.model.Nomenclature;
import org.ip.service.NomSklAttributeService;
import org.ipro.crud.EntityLookup;
import org.ipro.crud.LookupService;
import org.ipro.crud.ValidationException;
import org.ipro.form.DialogForm;
import org.ipro.form.FieldFactory;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.metadata.MetadataResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class NomenclatureItemFormContractTest {
    private final NomSklAttributeService bindings = mock(NomSklAttributeService.class);
    private final EntityLookup lookup = mock(EntityLookup.class);
    private final MetadataResolver metadata = new MetadataResolver();
    private final FieldFactory fields = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));
    private UI previous, currentUi;
    private final java.util.List<NomenclatureItemForm> forms = new java.util.ArrayList<>();

    @BeforeEach void ui() {
        previous = UI.getCurrent();
        currentUi = new UI();
        var session = mock(com.vaadin.flow.server.VaadinSession.class, RETURNS_DEEP_STUBS);
        when(session.hasLock()).thenReturn(true); currentUi.getInternals().setSession(session); UI.setCurrent(currentUi);
        when(lookup.search(AttributeType.class, List.of("code", "name"), "", 200)).thenReturn(List.of(type()));
    }
    @AfterEach void restore() { forms.forEach(NomenclatureItemForm::disposeOpening); UI.setCurrent(previous); currentUi = null; }
    private NomenclatureItemForm build() {
        var form = new NomenclatureItemForm(bindings, lookup);
        form.buildDescription(metadata.resolve(Nomenclature.class), fields); forms.add(form); return form;
    }
    private static Nomenclature saved() { var nom = new Nomenclature(); nom.setId(42L); nom.setName("Canonical"); return nom; }
    private static AttributeType type() { var type = new AttributeType("COLOR", "Цвет", AttributeValueType.STRING); type.setId(5L); return type; }
    private static Stream<Component> children(Component root) { return Stream.concat(Stream.of(root), root.getChildren().flatMap(NomenclatureItemFormContractTest::children)); }
    private static Button button(Component root, String text) { return children(root).filter(Button.class::isInstance).map(Button.class::cast).filter(b -> text.equals(b.getText())).findFirst().orElseThrow(); }
    @SuppressWarnings("unchecked") private static <T> Grid<T> grid(Component root, String id) {
        return (Grid<T>) children(root).filter(Grid.class::isInstance).filter(c -> id.equals(c.getId().orElse(null))).findFirst().orElseThrow();
    }
    private static DialogForm<?> dialog(NomenclatureItemForm form) {
        var block = children(form).filter(NomenclatureAttributesBlock.class::isInstance).findFirst().orElseThrow();
        var dialog = (DialogForm<?>) org.springframework.test.util.ReflectionTestUtils.getField(block, "activeDialog");
        assertThat(dialog).isNotNull(); assertThat(dialog.isOpened()).isTrue(); return dialog;
    }
    private static Checkbox required(DialogForm<?> dialog) { return children(dialog).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).filter(b -> "Обязателен в документе".equals(b.getLabel())).findFirst().orElseThrow(); }

    @Test void descriptionAndBuildDoNotReadDictionariesOrBindings() {
        var shell = new NomenclatureItemForm(bindings, lookup);
        shell.validateDescriptionBehavior(shell.describeLayout(metadata.resolve(Nomenclature.class)));
        assertThat(shell.getChildren()).isEmpty();
        var runtime = build();
        assertThat(children(runtime).filter(c -> "attributes".equals(c.getId().orElse(null)))).hasSize(1);
        assertThat(runtime.getBindingRegistry().getAll()).noneMatch(binding -> binding.getFieldName().equals("attributes"));
        verifyNoInteractions(bindings, lookup);
    }
    @Test void newEntityHasNoBindingQueryAndFirstSaveEnablesBlock() {
        var form = build(); form.initializeNewEntity();
        assertThat(button(form, "Привязать атрибут").isEnabled()).isFalse();
        verifyNoInteractions(bindings, lookup);
        var nom = saved(); form.applySavedState(() -> { form.applyPersistedEntity(nom); form.commitSnapshot(); });
        assertThat(button(form, "Привязать атрибут").isEnabled()).isTrue();
        assertThat(form.isDirty()).isFalse(); verify(bindings).findByNomenclature(nom); verifyNoInteractions(lookup);
    }
    @Test void accessChangesDoNotReloadBindingsOrTypeDictionary() {
        var form = build(); var nom = saved(); form.setEntity(nom);
        form.setReadOnly(true); form.setReadOnly(false); form.refreshExternalAccess();
        verify(bindings, times(1)).findByNomenclature(nom); verifyNoInteractions(lookup);
        assertThat(button(form, "Привязать атрибут").isEnabled()).isTrue();
    }
    @Test void lookupRunsOnlyWhenBindDialogOpensAndCancelDoesNotWrite() {
        var form = build(); form.setEntity(saved());
        verifyNoInteractions(lookup);
        button(form, "Привязать атрибут").click();
        var dialog = dialog(form); assertThat(dialog.getHeaderTitle()).contains("Canonical");
        assertThat(grid(dialog, "attribute-types").getListDataView().getItems()).hasSize(1);
        verify(lookup).search(AttributeType.class, List.of("code", "name"), "", 200);
        dialog.cancel(); verify(bindings, never()).bind(any(), any(), anyBoolean());
        assertThat(form.isDirty()).isFalse();
    }
    @Test void bindAndUnbindAreImmediateAndDoNotApplyOrCleanHeaderDraft() {
        var form = build(); var nom = saved(); form.setEntity(nom);
        ((TextField) form.getField("name")).setValue("Unsaved header");
        var row = new NomSklAttribute(nom, type(), true); row.setId(9L);
        when(bindings.findByNomenclature(nom)).thenReturn(List.of(row)).thenReturn(List.of());
        button(form, "Привязать атрибут").click(); var dialog = dialog(form);
        NomenclatureItemFormContractTest.<AttributeType>grid(dialog, "attribute-types").select(type()); required(dialog).setValue(true);
        dialog.ok();
        verify(bindings).bind(nom, type(), true);
        assertThat(dialog.isOpened()).isFalse(); assertThat(form.isDirty()).isTrue();
        assertThat(nom.getName()).isEqualTo("Canonical");
        Grid<NomSklAttribute> rows = grid(form, "attribute-bindings"); rows.select(row);
        button(form, "Отвязать").click(); verify(bindings).unbind(9L);
        assertThat(form.isDirty()).isTrue(); assertThat(nom.getName()).isEqualTo("Canonical");
        assertThat(((TextField) form.getField("name")).getValue()).isEqualTo("Unsaved header");
    }
    @Test void failedBindKeepsSelectionRequiredFlagAndDialogOpen() {
        var form = build(); var nom = saved(); form.setEntity(nom);
        doThrow(new ValidationException("Binding denied")).when(bindings).bind(any(), any(), anyBoolean());
        button(form, "Привязать атрибут").click(); var dialog = dialog(form);
        Grid<AttributeType> types = grid(dialog, "attribute-types"); types.select(type()); required(dialog).setValue(true);
        dialog.ok();
        assertThat(dialog.isOpened()).isTrue(); assertThat(types.asSingleSelect().getValue()).isEqualTo(type());
        assertThat(required(dialog).getValue()).isTrue(); assertThat(form.isDirty()).isFalse();
        verify(bindings).bind(nom, type(), true); verify(bindings, times(1)).findByNomenclature(nom);
    }
    @Test void missingSelectionDoesNotWriteAndRemainsInDialog() {
        var form = build(); form.setEntity(saved()); button(form, "Привязать атрибут").click();
        var dialog = dialog(form); dialog.ok();
        assertThat(dialog.isOpened()).isTrue(); verify(bindings, never()).bind(any(), any(), anyBoolean());
    }
    @Test void readOnlyCannotOpenOrSubmitBindDialog() {
        var form = build(); form.setEntity(saved()); button(form, "Привязать атрибут").click();
        var dialog = dialog(form); NomenclatureItemFormContractTest.<AttributeType>grid(dialog, "attribute-types").select(type());
        form.setReadOnly(true); assertThat(dialog.getOkButton().isEnabled()).isFalse(); dialog.ok();
        verify(bindings, never()).bind(any(), any(), anyBoolean());
        dialog.cancel(); button(form, "Привязать атрибут").click();
        verify(lookup, times(1)).search(AttributeType.class, List.of("code", "name"), "", 200);
    }
    @Test void savedHeaderRefreshKeepsCanonicalBindingsAndAccessChangeDoesNotClearSelection() {
        var form = build(); var nom = saved(); var row = new NomSklAttribute(nom, type(), true); row.setId(9L);
        when(bindings.findByNomenclature(any())).thenReturn(List.of(row)); form.setEntity(nom);
        Grid<NomSklAttribute> rows = grid(form, "attribute-bindings"); rows.select(row);
        form.setReadOnly(true); assertThat(button(form, "Отвязать").isEnabled()).isFalse();
        form.setReadOnly(false); assertThat(button(form, "Отвязать").isEnabled()).isTrue();
        form.applyPersistedEntity(saved());
        assertThat(rows.getListDataView().getItems()).containsExactly(row); assertThat(form.isDirty()).isFalse();
        verifyNoInteractions(lookup);
    }
    @Test void disposalClosesDialogWithoutWritingAndIsIdempotent() {
        var form = build(); form.setEntity(saved()); button(form, "Привязать атрибут").click();
        var dialog = dialog(form); form.disposeOpening(); form.disposeOpening();
        assertThat(dialog.isOpened()).isFalse(); dialog.ok();
        verify(bindings, never()).bind(any(), any(), anyBoolean());
    }
    @Test void previewUsesSameLayoutButNeverApplicationServicesOrRuntimeStateHandlers() {
        var preview = NomenclatureItemForm.preview(); preview.buildDescription(metadata.resolve(Nomenclature.class), fields);
        preview.setEntity(saved()); preview.setReadOnly(false);
        assertThat(preview.isReadOnly()).isTrue(); assertThat(preview.isDirty()).isFalse();
        assertThat(button(preview, "Привязать атрибут").isEnabled()).isFalse();
        assertThat(children(preview).filter(c -> "attributes".equals(c.getId().orElse(null)))).hasSize(1);
        verifyNoInteractions(bindings, lookup);
    }
}
