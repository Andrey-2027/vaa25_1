package org.ipro.form.builder;

import org.ipro.crud.BaseEntity;
import org.ipro.form.builder.layout.*;
import org.ipro.form.builtin.ListForm;
import org.ipro.form.registry.*;
import org.ipro.metadata.annotation.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListDetailDeclarationTest {
    @EntityMetadata public static class Parent extends BaseEntity { @FieldMetadata String name; }
    private ListFormCustomization declaration() {
        return new ListFormCustomization() {
            public Class<?> entityClass() { return Parent.class; }
            public void configure(ListFormVariants variants) {
                variants.detail(l -> l.of(l.queryList("rows", "test.rows").setParameter("owner", l.current())));
                variants.detail("right", l -> {
                    l.placement(ListDetailLayout.Placement.RIGHT);
                    return l.of(l.queryList("other", "test.other").setParameter("owner", l.current()));
                });
            }
        };
    }
    @Test void startupOnlyValidatesDeclarationsAndTheSelectedVariantInstallsOneDetail() {
        var registry = new FormRegistry();
        var factory = mock(EmbeddedQueryListFactory.class);
        var beans = new DefaultListableBeanFactory(); beans.registerSingleton("queryLists", factory);
        var registrar = new ListFormCustomizationRegistrar(registry, List.of(declaration()));
        registrar.setBeanFactory(beans); registrar.afterPropertiesSet(); registrar.afterSingletonsInstantiated();
        verify(factory, times(2)).validate(any(QueryListNode.class), eq(Parent.class));
        verifyNoMoreInteractions(factory);
        var form = mock(ListForm.class); var context = FormContext.builder(Parent.class).parameter("variant", "right").build();
        registry.getListCustomizers(Parent.class, null).forEach(customizer -> customizer.customize(form, context));
        var layout = ArgumentCaptor.forClass(ListDetailLayout.class);
        verify(form).configureDetail(layout.capture(), same(context));
        assertThat(layout.getValue().placement()).isEqualTo(ListDetailLayout.Placement.RIGHT);
    }
    @Test void queryDetailRequiresAnOptionalFactoryButEntityOnlyDetailDoesNot() {
        var registrar = new ListFormCustomizationRegistrar(new FormRegistry(), List.of(declaration()));
        registrar.afterPropertiesSet();
        assertThatThrownBy(registrar::afterSingletonsInstantiated).hasMessageContaining("factory is not installed");
        var entities = new ListFormCustomization() {
            public Class<?> entityClass() { return Parent.class; }
            public void configure(ListFormVariants variants) { variants.detail(l -> l.of(l.list("rows", Parent.class))); }
        };
        var standalone = new ListFormCustomizationRegistrar(new FormRegistry(), List.of(entities));
        standalone.afterPropertiesSet(); standalone.afterSingletonsInstantiated();
    }
    @Test void duplicateDetailsAndBindingsToNonexistentFormInputsAreRejected() {
        var variants = new ListFormVariants(); variants.detail(l -> l.of());
        assertThatThrownBy(() -> variants.detail(l -> l.of())).hasMessageContaining("Duplicate");
        var metadata = new org.ipro.metadata.MetadataResolver().resolve(Parent.class);
        assertThatThrownBy(() -> ListDetailLayout.describe(metadata, l -> l.of(l.queryList("rows", "test.rows")
                .setParameter("owner", new SelectionValue.FieldValue("name")))))
                .hasMessageContaining("not bound");
    }
}
