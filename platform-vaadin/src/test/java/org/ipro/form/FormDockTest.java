package org.ipro.form;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.tabs.TabSheet;
import com.vaadin.flow.component.textfield.TextField;
import jakarta.persistence.ManyToOne;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.GenericOwnedSectionService;
import org.ipro.crud.LookupService;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.SectionNode;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.builtin.ItemTable;
import org.ipro.form.registry.FormRegistry;
import org.ipro.form.registry.FormResolver;
import org.ipro.form.spi.FormSettingsStore;
import org.ipro.form.spi.GridViewStore;
import org.ipro.metadata.HasDisplayName;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.ipro.metadata.annotation.Lookup;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.metadata.annotation.TableSections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LG-01: универсальный внутренний контейнер {@link FormDock} и его интеграция с {@link ItemForm},
 * секциями и {@link EntityField}.
 */
class FormDockTest {

    @EntityMetadata(itemFormTitle = "Справочник", listFormTitle = "Справочники")
    public static class Ref extends BaseEntity implements HasDisplayName {
        @FieldMetadata(label = "Наименование")
        String name;

        @Override
        public String getDisplayName() {
            return name == null ? "" : name;
        }
    }

    @EntityMetadata(itemFormTitle = "Документ", listFormTitle = "Документы")
    @TableSections({Line.class, SecondLine.class})
    public static class Doc extends BaseEntity {
        @FieldMetadata(label = "Код", order = 10)
        String code;

        @ManyToOne
        @Lookup(entity = Ref.class)
        @FieldMetadata(label = "Филиал", order = 20)
        Ref branch;
    }

    @TableSectionMetadata(parentEntity = Doc.class, parentField = "doc", title = "Позиции")
    public static class Line extends BaseEntity {
        Doc doc;
        @FieldMetadata(label = "Значение")
        String value;
    }

    @TableSectionMetadata(parentEntity = Doc.class, parentField = "doc", title = "Услуги")
    public static class SecondLine extends BaseEntity {
        Doc doc;
        @FieldMetadata(label = "Описание")
        String description;
    }

    private final MetadataResolver metadata = new MetadataResolver();
    private final SelectionFormAssembler selections = mock(SelectionFormAssembler.class);
    private final FieldFactory fields = new FieldFactory(mock(LookupService.class), selections);
    private UI ui;

    @BeforeEach
    void attachUi() {
        ui = new UI();
        UI.setCurrent(ui);
        var session = mock(com.vaadin.flow.server.VaadinSession.class, RETURNS_DEEP_STUBS);
        when(session.getErrorHandler()).thenReturn(null);
        ui.getInternals().setSession(session);
        when(selections.resolveColumns(Ref.class))
                .thenReturn(new SelectionFormAssembler.ResolvedSelection(List.of(), "Выбор"));
    }

    @AfterEach
    void detachUi() {
        UI.setCurrent(null);
    }

    @Test
    void dockOrganizesTopMainBottomAndPreservesInstancesAcrossVisibilityChanges() {
        Span topFirst = new Span("top-1");
        Span topSecond = new Span("top-2");
        Div mainA = new Div(new Span("main-a"));
        Div mainB = new Div(new Span("main-b"));
        Span bottom = new Span("bottom");

        FormDock dock = new FormDock(mainA);
        dock.addTop(topFirst, topSecond);
        dock.addBottom(bottom);

        assertThat(dock.getClassNames()).contains("ipro-dock");
        assertThat(dock.getHeightMode()).isEqualTo(FormDock.HeightMode.FILL);
        assertThat(dock.topSlot().getChildren().toList()).containsExactly(topFirst, topSecond);
        assertThat(dock.getMain()).isSameAs(mainA);
        assertThat(dock.mainSlot().getChildren().toList()).containsExactly(mainA);
        assertThat(dock.bottomSlot().getChildren().toList()).containsExactly(bottom);

        dock.setAreaVisible(FormDock.Area.TOP, false);
        dock.setAreaVisible(FormDock.Area.MAIN, false);
        dock.setAreaVisible(FormDock.Area.BOTTOM, false);
        assertThat(dock.isAreaVisible(FormDock.Area.TOP)).isFalse();
        assertThat(dock.isAreaVisible(FormDock.Area.MAIN)).isFalse();
        assertThat(dock.isAreaVisible(FormDock.Area.BOTTOM)).isFalse();
        assertThat(dock.topSlot().hasClassName("ipro-dock-hidden")).isTrue();
        assertThat(dock.mainSlot().hasClassName("ipro-dock-hidden")).isTrue();
        assertThat(dock.bottomSlot().hasClassName("ipro-dock-hidden")).isTrue();

        dock.setAreaVisible(FormDock.Area.TOP, true);
        dock.setAreaVisible(FormDock.Area.MAIN, true);
        assertThat(dock.topSlot().getChildren().toList()).containsExactly(topFirst, topSecond);
        assertThat(dock.mainSlot().getChildren().toList()).containsExactly(mainA);

        dock.setMain(mainA);
        assertThat(dock.getMain()).isSameAs(mainA);

        dock.setMain(mainB);
        assertThat(dock.getMain()).isSameAs(mainB);
        assertThat(dock.mainSlot().getChildren().toList()).containsExactly(mainB);

        dock.syncHeightModeFrom("auto");
        assertThat(dock.getHeightMode()).isEqualTo(FormDock.HeightMode.AUTO);
        assertThat(dock.hasClassName("ipro-dock-auto")).isTrue();

        dock.syncHeightModeFrom(null);
        assertThat(dock.getHeightMode()).isEqualTo(FormDock.HeightMode.AUTO);

        dock.syncHeightModeFrom("100%");
        assertThat(dock.getHeightMode()).isEqualTo(FormDock.HeightMode.FILL);
        assertThat(dock.hasClassName("ipro-dock-auto")).isFalse();

        assertThatThrownBy(() -> new FormDock(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> dock.setMain(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void simpleCardPlacesFieldsInDockMainAndDocumentMovesHeaderToTopWhenSectionAttaches() {
        var form = new ItemForm<Doc>(metadata.resolve(Doc.class), fields);
        FormDock dock = FormDock.forForm(form);

        assertThat(form.hasClassName("ipro-item-form")).isTrue();
        assertThat(dock.getMain()).isSameAs(form.getFormLayout());
        assertThat(dock.topSlot().getChildren().toList()).contains(CommandBar.forForm(form));
        assertThat(dock.bottomSlot().getChildren().toList()).contains(form.getFooter());
        assertThat(form.getFooter().isVisible()).isFalse();

        // Single attached section moves header fields to dock.top and sections to dock.main.
        sectionFactory().attachTableSections(form, Doc.class, List.of(Line.class));
        assertThat(dock.topSlot().getChildren().toList()).contains(form.getFormLayout());
        assertThat(dock.getMain()).isNotSameAs(form.getFormLayout());
        assertThat(dock.getMain().isVisible()).isTrue();
        assertThat(descendants(dock.getMain()).filter(ItemTable.class::isInstance)).hasSize(1);
        assertThat(descendants(dock.getMain()).filter(H4.class::isInstance))
                .singleElement()
                .satisfies(h -> assertThat(h.hasClassName("ipro-section-heading-sr")).isTrue());

        // Second section upgrades the main section container to TabSheet.
        var formTwo = new ItemForm<Doc>(metadata.resolve(Doc.class), fields);
        sectionFactory().attachTableSections(formTwo, Doc.class);
        FormDock dockTwo = FormDock.forForm(formTwo);
        assertThat(dockTwo.topSlot().getChildren().toList()).contains(formTwo.getFormLayout());
        assertThat(descendants(dockTwo.getMain()).filter(TabSheet.class::isInstance)).hasSize(1);
    }

    @Test
    void explicitSectionPlacementKeepsAuthorOrderInDockMain() {
        var layout = new ItemFormLayout(List.of(new SectionNode(Line.class), new SectionNode(SecondLine.class)));
        var form = new ItemForm<Doc>(metadata.resolve(Doc.class), fields, layout);
        sectionFactory().attachTableSections(form, Doc.class);

        FormDock dock = FormDock.forForm(form);
        assertThat(dock.getMain()).isSameAs(form.getFormLayout());
        assertThat(form.getTableSections()).hasSize(2);
    }

    @Test
    void entityFieldInsideItemFormClearsRedundantLabelPlaceholderWhileKeepingAccessibleName() {
        var form = new ItemForm<Doc>(metadata.resolve(Doc.class), fields);
        EntityField<Ref> branch = form.entityField("branch");

        TextField input = descendants(branch)
                .filter(TextField.class::isInstance)
                .map(TextField.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(branch.getLabel()).isEmpty();
        assertThat(input.getPlaceholder()).isEmpty();
        assertThat(input.getAriaLabel()).contains("Филиал");
    }

    @SuppressWarnings("unchecked")
    private TableSectionFactory sectionFactory() {
        var context = mock(ApplicationContext.class);
        when(context.getBean(GridViewStore.class)).thenReturn(mock(GridViewStore.class));
        when(context.getBean(FormSettingsStore.class)).thenReturn(mock(FormSettingsStore.class));
        when(context.getBean(LookupService.class)).thenReturn(mock(LookupService.class));
        ObjectProvider<FormResolver> provider = mock(ObjectProvider.class);
        var resolver = mock(FormResolver.class);
        when(resolver.getFormRegistry()).thenReturn(new FormRegistry());
        when(provider.getObject()).thenReturn(resolver);
        return new TableSectionFactory(metadata, fields, context,
                mock(GenericOwnedSectionService.class), provider, List.of());
    }

    private static Stream<Component> descendants(Component root) {
        if (root instanceof TabSheet sheet) {
            return Stream.concat(Stream.of(root), java.util.stream.IntStream.range(0, sheet.getTabCount())
                    .mapToObj(i -> sheet.getComponent(sheet.getTabAt(i)))
                    .flatMap(FormDockTest::descendants));
        }
        return Stream.concat(Stream.of(root), root.getChildren().flatMap(FormDockTest::descendants));
    }
}
