package org.ip.views.forms;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.textfield.TextField;
import org.ip.config.DataInitializer;
import org.ip.model.AttributeType;
import org.ip.model.AttributeValueType;
import org.ip.model.NomSklAttribute;
import org.ip.model.NomAttributeValue;
import org.ip.model.Nomenclature;
import org.ip.model.UnitOfMeasurement;
import org.ip.repository.UnitOfMeasurementRepository;
import org.ip.service.NomSklAttributeService;
import org.ipro.crud.EntityLookup;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.data.EntityDataAccess;
import org.ipro.events.EventSource;
import org.ipro.form.DialogForm;
import org.ipro.form.FieldFactory;
import org.ipro.metadata.MetadataResolver;
import org.ipro.rls.AccessGrantRepository;
import org.ipro.rls.RlsTestFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real write-through block + canonical C5 boundary; the header is deliberately not saved. */
@SpringBootTest(classes = org.ip.Application.class)
class NomenclatureItemFormFlowIT {
    @MockitoBean DataInitializer dataInitializer;
    @Autowired NomSklAttributeService bindings;
    @Autowired EntityLookup lookup;
    @Autowired FieldFactory fields;
    @Autowired MetadataResolver metadata;
    @Autowired EntityDataAccess access;
    @Autowired MetadataDrivenAggregateSaveService aggregates;
    @Autowired AccessGrantRepository grants;
    @Autowired UnitOfMeasurementRepository units;
    private UI previous, currentUi;

    @BeforeEach void ui() {
        previous = UI.getCurrent(); currentUi = new UI();
        var session = mock(com.vaadin.flow.server.VaadinSession.class, RETURNS_DEEP_STUBS);
        when(session.hasLock()).thenReturn(true); currentUi.getInternals().setSession(session); UI.setCurrent(currentUi);
    }
    @AfterEach void restore() { UI.setCurrent(previous); currentUi = null; SecurityContextHolder.clearContext(); }
    private NomenclatureItemForm open(Nomenclature nom) {
        var form = new NomenclatureItemForm(bindings, lookup);
        form.buildDescription(metadata.resolve(Nomenclature.class), fields); form.setEntity(nom); return form;
    }
    private record Fixture(Nomenclature nom, AttributeType type) { }
    private Fixture fixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String actor = RlsTestFixture.authenticateAsSuperuser(grants);
        RlsTestFixture.grantC5EntityRead(grants, actor, Nomenclature.class, AttributeType.class, NomSklAttribute.class, UnitOfMeasurement.class);
        var unit = units.save(new UnitOfMeasurement("u" + suffix, "Unit " + suffix, "U" + suffix));
        var type = access.create(AttributeType.class, new AttributeType("T" + suffix, "Type " + suffix, AttributeValueType.STRING));
        var nom = aggregates.save(new Nomenclature("N" + suffix, "Canonical " + suffix, unit),
            List.of(MetadataDrivenAggregateSaveService.SectionInput.attached(NomAttributeValue.class, List.of())),
            EventSource.UI).aggregate();
        return new Fixture(nom, type);
    }
    private static Stream<Component> children(Component root) { return Stream.concat(Stream.of(root), root.getChildren().flatMap(NomenclatureItemFormFlowIT::children)); }
    private static Button button(Component root, String text) { return children(root).filter(Button.class::isInstance).map(Button.class::cast).filter(b -> text.equals(b.getText())).findFirst().orElseThrow(); }
    private static DialogForm<?> dialog(NomenclatureItemForm form) {
        var block = children(form).filter(NomenclatureAttributesBlock.class::isInstance).findFirst().orElseThrow();
        var dialog = (DialogForm<?>) org.springframework.test.util.ReflectionTestUtils.getField(block, "activeDialog");
        assertThat(dialog).isNotNull(); assertThat(dialog.isOpened()).isTrue(); return dialog;
    }
    @SuppressWarnings("unchecked") private static <T> Grid<T> grid(Component root, String id) { return (Grid<T>) children(root).filter(Grid.class::isInstance).filter(c -> id.equals(c.getId().orElse(null))).findFirst().orElseThrow(); }
    private static Checkbox required(DialogForm<?> dialog) { return children(dialog).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).filter(c -> "Обязателен в документе".equals(c.getLabel())).findFirst().orElseThrow(); }

    @Test void bindAndUnbindSurviveDiscardedHeaderAndDoNotMakeCleanHeaderDirty() {
        var data = fixture(); var nom = data.nom();
        var form = open(nom); assertThat(form.isDirty()).isFalse();
        button(form, "Привязать атрибут").click(); var bindDialog = dialog(form);
        NomenclatureItemFormFlowIT.<AttributeType>grid(bindDialog, "attribute-types").select(data.type());
        required(bindDialog).setValue(true); bindDialog.ok();
        assertThat(bindDialog.isOpened()).isFalse(); assertThat(form.isDirty()).isFalse();
        assertThat(bindings.findByNomenclature(nom)).singleElement().satisfies(row -> {
            assertThat(row.getAttrType().getId()).isEqualTo(data.type().getId()); assertThat(row.isRequired()).isTrue();
        });
        ((TextField) form.getField("name")).setValue("Discard this header draft");
        assertThat(form.isDirty()).isTrue(); form.disposeOpening();
        var reloaded = access.detail(Nomenclature.class, nom.getId()).orElseThrow();
        assertThat(reloaded.getName()).isEqualTo(nom.getName());
        var reopened = open(reloaded);
        Grid<NomSklAttribute> rows = grid(reopened, "attribute-bindings");
        rows.select(rows.getListDataView().getItems().findFirst().orElseThrow());
        button(reopened, "Отвязать").click();
        assertThat(bindings.findByNomenclature(reloaded)).isEmpty();
        assertThat(reopened.isDirty()).isFalse(); reopened.disposeOpening();
    }

    @Test void aMissingBindingCreateGrantKeepsDialogOpenAndDatabaseUnchanged() {
        var data = fixture();
        String actor = "nom-ui-" + UUID.randomUUID().toString().substring(0, 8);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, "unused", List.of()));
        RlsTestFixture.grantC5EntityRead(grants, actor, Nomenclature.class, AttributeType.class, NomSklAttribute.class, UnitOfMeasurement.class);
        var form = open(access.detail(Nomenclature.class, data.nom().getId()).orElseThrow());
        assertThat(button(form, "Привязать атрибут").isEnabled()).isTrue();
        assertThatThrownBy(() -> bindings.bind(data.nom(), data.type(), false))
            .isInstanceOf(org.ipro.rls.c5.C5AccessDeniedException.class);
        button(form, "Привязать атрибут").click(); var bindDialog = dialog(form);
        NomenclatureItemFormFlowIT.<AttributeType>grid(bindDialog, "attribute-types").select(data.type()); bindDialog.ok();
        assertThat(bindDialog.isOpened()).isTrue();
        assertThat(bindings.findByNomenclature(data.nom())).isEmpty(); assertThat(form.isDirty()).isFalse();
        form.disposeOpening();
    }
}
