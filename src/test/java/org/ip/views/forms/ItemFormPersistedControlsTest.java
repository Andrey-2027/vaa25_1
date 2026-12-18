package org.ip.views.forms;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import org.ip.application.catalog.AttributeValuePermissions;
import org.ip.model.AttributeType;
import org.ip.model.AttributeValueType;
import org.ip.model.Nomenclature;
import org.ip.service.AttributeValueService;
import org.ip.service.NomSklAttributeService;
import org.ipro.form.FieldFactory;
import org.ipro.form.action.ReadOnlyReason;
import org.ipro.metadata.EntityMetadataInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ItemFormPersistedControlsTest {
    @Test
    void nomenclatureBindingCommandsFollowTheFirstPersistedEntityAndReadOnlyReason() {
        var service = mock(NomSklAttributeService.class);
        var form = new NomenclatureItemForm(service, mock(org.ipro.crud.EntityLookup.class));
        form.buildDescription(metadata(Nomenclature.class), mock(FieldFactory.class));
        form.initializeNewEntity();
        var bind = button(form, "Привязать атрибут");
        assertThat(bind.isEnabled()).isFalse();
        var saved = new Nomenclature();
        saved.setId(42L);

        form.applyPersistedEntity(saved);

        assertThat(bind.isEnabled()).isTrue();
        verify(service).findByNomenclature(saved);
        form.setReadOnly(ReadOnlyReason.requested());
        assertThat(bind.isEnabled()).isFalse();
        form.applyPersistedEntity(saved);
        assertThat(bind.isEnabled()).isFalse();
    }

    @Test
    void attributeValueCommandsFollowTheFirstPersistedTypeAndReadOnlyReason() {
        var service = mock(AttributeValueService.class);
        var permissions = mock(AttributeValuePermissions.class);
        when(permissions.canCreateValue()).thenReturn(true);
        var form = new AttributeTypeForm(metadata(AttributeType.class), mock(FieldFactory.class), service, permissions);
        var add = button(form, "Добавить значение");
        assertThat(add.isEnabled()).isFalse();
        var saved = new AttributeType();
        saved.setId(43L);
        saved.setValueType(AttributeValueType.ENUM);

        form.applyPersistedEntity(saved);

        assertThat(add.isEnabled()).isTrue();
        verify(service).findByAttrType(saved);
        form.setReadOnly(ReadOnlyReason.requested());
        assertThat(add.isEnabled()).isFalse();
        form.applyPersistedEntity(saved);
        assertThat(add.isEnabled()).isFalse();
    }

    private static EntityMetadataInfo metadata(Class<?> type) {
        var metadata = mock(EntityMetadataInfo.class);
        doReturn(type).when(metadata).getEntityClass();
        when(metadata.getFormFields()).thenReturn(List.of());
        return metadata;
    }

    private static Button button(Component root, String text) {
        return descendants(root).filter(Button.class::isInstance).map(Button.class::cast)
            .filter(button -> text.equals(button.getText())).findFirst().orElseThrow();
    }

    private static Stream<Component> descendants(Component root) {
        return Stream.concat(Stream.of(root), root.getChildren().flatMap(ItemFormPersistedControlsTest::descendants));
    }
}
