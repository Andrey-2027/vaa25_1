package org.ipro.form.coordinator;

import org.ipro.crud.BaseEntity;
import org.ipro.data.presentation.EntityPresentationService;
import org.ipro.form.FieldFactory;
import org.ipro.form.builtin.ItemForm;
import org.ipro.metadata.EntityMetadataInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ItemFormTitleTest {
    public static class Document extends BaseEntity { }

    @Test
    @SuppressWarnings("unchecked")
    void creationSavedAndReadOnlyTitlesUseCanonicalPresentation() {
        var metadata = mock(EntityMetadataInfo.class);
        doReturn(Document.class).when(metadata).getEntityClass();
        when(metadata.getItemFormTitle()).thenReturn("Номенклатура");
        when(metadata.getFormFields()).thenReturn(List.of());
        var form = new ItemForm<Document>(metadata, mock(FieldFactory.class));
        var context = mock(ApplicationContext.class);
        var presentations = mock(EntityPresentationService.class);
        var provider = mock(ObjectProvider.class);
        when(context.getBeanProvider(EntityPresentationService.class)).thenReturn(provider);
        when(provider.getIfAvailable()).thenReturn(presentations);
        form.initializeNewEntity(Map.of());
        assertThat(ItemFormWrapperView.titleFor(context, form, null)).isEqualTo("Номенклатура (создание)");
        verifyNoInteractions(presentations);

        var saved = new Document();
        saved.setId(42L);
        form.applyPersistedEntity(saved);
        var ref = new EntityPresentationService.Reference(Document.class, 42L);
        when(presentations.resolve(List.of(ref))).thenReturn(Map.of(ref, "Болт М8"));
        assertThat(ItemFormWrapperView.titleFor(context, form, null)).isEqualTo("Болт М8 (Номенклатура)");
        form.setReadOnly(true);
        assertThat(ItemFormWrapperView.titleFor(context, form, null))
            .isEqualTo("Болт М8 (Номенклатура) (просмотр)");
        // A failed optional presentation (including a detached legacy display getter)
        // must not prevent opening the already-loaded, access-checked card.
        when(presentations.resolve(List.of(ref))).thenThrow(new IllegalStateException("private backend details"));
        assertThat(ItemFormWrapperView.titleFor(context, form, null))
            .isEqualTo("#42 (Номенклатура) (просмотр)");
        assertThat(form.peekEntity()).isSameAs(saved);
    }
}
