package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.tabs.TabSheet;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import jakarta.persistence.Entity;
import jakarta.persistence.ManyToOne;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.GenericOwnedSectionService;
import org.ipro.crud.LookupService;
import org.ipro.filtergrid.jpa.JpaFilterGrid;
import org.ipro.filtergrid.grouping.GroupableJpaFilterGrid;
import org.ipro.form.CommandBar;
import org.ipro.form.EntityField;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormDock;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.TableSectionFactory;
import org.ipro.form.builder.External;
import org.ipro.form.builder.FormFor;
import org.ipro.form.builder.ValueType;
import org.ipro.form.builder.layout.FormAdjust;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.Layout;
import org.ipro.form.registry.EmbeddedListFactory;
import org.ipro.form.registry.FormRegistry;
import org.ipro.form.registry.FormResolver;
import org.ipro.form.spi.FormSettingsStore;
import org.ipro.form.spi.GridViewStore;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.HasDisplayName;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.ipro.metadata.annotation.FieldType;
import org.ipro.metadata.annotation.Lookup;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.metadata.annotation.TableSections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.data.domain.Page;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LG-03: рендер групп ({@code horizontal} с {@code compact}/{@code fill}, {@code vertical}),
 * вложенного {@code dock} и режима {@code gridOnly()} в {@link ItemForm} и {@link ListForm}.
 */
class ItemFormLayoutGroupsRenderTest {

    @Entity
    @EntityMetadata(itemFormTitle = "Цех", listFormTitle = "Цеха")
    public static class Ref extends BaseEntity implements HasDisplayName {
        @FieldMetadata(order = 10, label = "Код") String code;
        @FieldMetadata(order = 20, label = "Наименование") String name;
        @Override public String getDisplayName() { return name == null ? "" : name; }
    }

    @Entity
    @EntityMetadata(itemFormTitle = "Накладная", listFormTitle = "Накладные")
    @TableSections({Row.class})
    public static class Doc extends BaseEntity {
        @FieldMetadata(order = 10, label = "Номер") String number;
        @FieldMetadata(order = 20, label = "Дата") LocalDate date;
        @FieldMetadata(order = 30, label = "Журнал") String journal;
        @ManyToOne @Lookup(entity = Ref.class) @FieldMetadata(order = 40, label = "Цех приёмщик") Ref receiving;
        @ManyToOne @Lookup(entity = Ref.class) @FieldMetadata(order = 50, label = "Цех сдатчик") Ref transferring;
        @FieldMetadata(order = 60, label = "Черновик") Boolean draft;
        @FieldMetadata(order = 70, label = "Комментарий", type = FieldType.TEXT_AREA) String comment;
    }

    @TableSectionMetadata(parentEntity = Doc.class, parentField = "doc", title = "Позиции")
    public static class Row extends BaseEntity {
        Doc doc;
        @FieldMetadata(label = "Позиция") String title;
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

    @FormFor(Doc.class)
    static class GroupedReceiptCard extends ItemForm<Doc> {
        final External<Doc, String, TextField> note = external("note", ValueType.of(String.class),
                () -> new TextField("Внешняя заметка")).bind(d -> "", (d, v) -> { });

        @Override
        protected ItemFormLayout layout(Layout l) {
            return l.of(
                    l.horizontal("header", l.field("number").setWidth("10em"), l.field("date").setWidth("12em")).compact(),
                    l.horizontal(
                            l.vertical("left-group", l.fields("journal", "receiving"))
                                    .setTitle("Основные реквизиты"),
                            l.vertical("right-group", l.field("transferring"), l.field("draft"), note.element(l))
                                    .setTitle("Дополнительно")
                    ).fill(),
                    l.remainingFields()
            );
        }

        @Override
        protected void adjust(FormAdjust a) {
            a.element("left-group").setWidth("360px");
        }
    }

    @FormFor(value = Doc.class, variant = "docked")
    static class DockedReceiptCard extends ItemForm<Doc> {
        @Override
        protected ItemFormLayout layout(Layout l) {
            return l.of(
                    l.dock("document")
                            .top(
                                    l.field("journal"),
                                    l.horizontal(l.field("number"), l.field("date")).compact(),
                                    l.fields("receiving", "transferring")
                            )
                            .main(l.section(Row.class))
                            .bottom(l.field("comment"), l.field("draft"))
            );
        }
    }

    @FormFor(value = Doc.class, variant = "grid-only-list")
    static class GridOnlyListCard extends ItemForm<Doc> {
        @Override
        protected ItemFormLayout layout(Layout l) {
            return l.of(
                    l.horizontal(
                            l.vertical(l.remainingFields()),
                            l.vertical(l.list("refs", Ref.class).gridOnly())
                    ).fill()
            );
        }
    }

    @Test
    void rendersCompactAndFillGroupsWithBindingsWidthsSingleRootAndNoSyntheticDomIds() {
        var form = new GroupedReceiptCard();
        form.buildDescription(metadata.resolve(Doc.class), fields);

        // All bindings intact, including fields(...) and External inside nested vertical groups.
        assertThat(form.getBindingRegistry().getAll()).extracting(b -> b.getFieldName())
                .containsExactly("number", "date", "journal", "receiving", "transferring", "draft", "note", "comment");
        assertThat(form.getField("receiving")).isInstanceOf(EntityField.class);
        assertThat(form.getField("draft")).isInstanceOf(Checkbox.class);
        assertThat(form.getField("comment")).isInstanceOf(TextArea.class);

        // Explicit IDs published; anonymous synthetic IDs ($horizontal:1) never published to DOM.
        var domIds = tree(form).flatMap(c -> c.getId().stream()).toList();
        assertThat(domIds).contains("header", "left-group", "right-group", "number", "date");
        assertThat(domIds).noneMatch(id -> id.startsWith("$"));

        // Compact horizontal header has compact row class and fixed-width editor cells.
        Component header = byId(form, "header");
        assertThat(header.getElement().getClassList()).contains("ipro-group", "ipro-group-horizontal", "ipro-group-mode-compact");
        var headerRow = header.getChildren().filter(Div.class::isInstance).findFirst().orElseThrow();
        assertThat(headerRow.getElement().getClassList()).contains("ipro-group-row", "ipro-group-compact");
        var cells = headerRow.getChildren().toList();
        assertThat(cells).hasSize(2);
        assertThat(cells.get(0).getElement().getClassList()).contains("ipro-group-cell-first", "ipro-group-item-fixed");
        assertThat(cells.get(1).getElement().getClassList()).contains("ipro-group-cell-compact", "ipro-group-item-fixed");

        // Field width applies to editor; group width applies to container root (with single root including H4 title).
        assertThat(form.getField("number").getElement().getStyle().get("width")).isEqualTo("10em");
        Component leftGroup = byId(form, "left-group");
        assertThat(leftGroup.getElement().getStyle().get("width")).isEqualTo("360px");
        assertThat(leftGroup.getChildren().filter(H4.class::isInstance).map(c -> ((H4) c).getText()))
                .containsExactly("Основные реквизиты");
        assertThat(leftGroup.getChildren().filter(FormLayout.class::isInstance)).hasSize(1);
    }

    @Test
    void nestedDockUsesFormDockWithoutDuplicatingCommandBarAndMountsSectionInMain() {
        var form = new DockedReceiptCard();
        form.buildDescription(metadata.resolve(Doc.class), fields);
        FormDock nested = (FormDock) byId(form, "document");
        assertThat(nested.mainSlot().isVisible()).isFalse();
        assertThat(nested.topSlot().isVisible()).isTrue();
        assertThat(nested.bottomSlot().isVisible()).isTrue();
        sectionFactory().attachTableSections(form, Doc.class);

        // Exactly one CommandBar on the form (host), never duplicated by nested dock.
        assertThat(tree(form).filter(CommandBar.class::isInstance)).hasSize(1);

        // Nested dock sits inside formLayout, with top fields/groups, section in main, bottom fields.
        assertThat(nested.mainSlot().isVisible()).isTrue();
        assertThat(nested.hasClassName("ipro-dock-nested")).isTrue();
        assertThat(tree(nested.topSlot()).filter(FormLayout.FormItem.class::isInstance)).hasSize(5);
        assertThat(tree(nested.mainSlot()).filter(ItemTable.class::isInstance)).hasSize(1);
        assertThat(tree(nested.bottomSlot()).filter(FormLayout.FormItem.class::isInstance)).hasSize(2);
        assertThat(form.getTableSections()).hasSize(1);

        // Host dock preserves author layout in main (no auto-document rewrite).
        assertThat(FormDock.forForm(form).getMain()).isSameAs(form.getFormLayout());
    }

    @Test
    void embeddedListGridOnlyHidesToolbarFiltersAndVisualFilterChromeWhileKeepingColumnsAndAccess() {
        var createdLists = new ArrayList<ListForm<Ref, Long>>();
        EmbeddedListFactory listFactory = new EmbeddedListFactory() {
            @Override public boolean canRead(Class<?> entityClass) { return true; }
            @Override public ListForm<?, ?> create(Class<? extends IdentifiableEntity<Long>> entityClass,
                                                   String ignored, Map<String, Object> openingFilters) {
                var grid = new JpaFilterGrid<Ref>(Ref.class, (spec, page) -> Page.empty(page));
                var list = new ListForm<Ref, Long>(metadata.resolve(Ref.class), grid);
                list.setOpeningContextFilters(openingFilters);
                createdLists.add(list);
                return list;
            }
        };

        var form = new GridOnlyListCard();
        form.setEmbeddedListFactory(listFactory);
        form.buildDescription(metadata.resolve(Doc.class), fields);
        var saved = new Doc();
        saved.setId(5L);
        form.setEntity(saved);
        ui.add(form);

        assertThat(createdLists).hasSize(1);
        var list = createdLists.getFirst();
        assertThat(list.isGridOnly()).isTrue();
        assertThat(list.hasClassName("ipro-grid-only")).isTrue();
        assertThat(CommandBar.forForm(list).isVisible()).isFalse();
        assertThat(list.getToolbar().isVisible()).isFalse();
        assertThat(list.getGrid().getColumns()).hasSize(2);
        // Only the header with column titles remains.
        assertThat(list.getGrid().getHeaderRows()).hasSize(1);
    }

    @Test
    void gridOnlyRoundTripPreservesSearchSortingAndPreviouslyHiddenControls() {
        var filters = new GroupableJpaFilterGrid<Ref>(Ref.class, (spec, page) -> Page.empty(page),
                mock(jakarta.persistence.EntityManager.class));
        var list = new ListForm<Ref, Long>(metadata.resolve(Ref.class), filters);
        list.setPadding(false);
        list.getFilterPanel().setVisible(false);
        filters.setVisualFilterButtonVisible(false);
        filters.enableQuickSearch().setQuickSearchTerm("test");
        var grid = list.getGrid();
        var first = grid.getColumns().getFirst();
        var editor = grid.getHeaderRows().getLast().getCell(first).getComponent();
        assertThat(editor).isNotNull();
        grid.sort(com.vaadin.flow.component.grid.GridSortOrder.asc(first).build());
        var order = grid.getSortOrder();
        for (boolean grouping : List.of(true, false)) {
            filters.setGroupingButtonVisible(grouping);
            list.setGridOnly(true);
            list.setGridOnly(true);
            assertThat(grid.getHeaderRows()).hasSize(1);
            assertThat(filters.getQuickSearchField().isVisible()).isFalse();
            assertThat(filters.isGroupingButtonVisible()).isFalse();
            list.setGridOnly(false);
            assertThat(grid.getHeaderRows()).hasSize(2);
            assertThat(grid.getHeaderRows().getLast().getCell(first).getComponent()).isSameAs(editor);
            assertThat(grid.getColumns().getFirst()).isSameAs(first);
            assertThat(grid.getSortOrder()).isEqualTo(order);
            assertThat(filters.getQuickSearchField().isVisible()).isTrue();
            assertThat(filters.getQuickSearchTerm()).isEqualTo("test");
            assertThat(filters.isGroupingButtonVisible()).isEqualTo(grouping);
            assertThat(filters.isVisualFilterButtonVisible()).isFalse();
            assertThat(list.isPadding()).isFalse();
            assertThat(list.isSpacing()).isTrue();
            assertThat(list.getFilterPanel().isVisible()).isFalse();
        }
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

    private static Component byId(Component root, String id) {
        return tree(root).filter(c -> c.getId().map(id::equals).orElse(false)).findFirst().orElseThrow();
    }

    private static Stream<Component> tree(Component root) {
        if (root instanceof TabSheet sheet) {
            return Stream.concat(Stream.of(root), java.util.stream.IntStream.range(0, sheet.getTabCount())
                    .mapToObj(i -> sheet.getComponent(sheet.getTabAt(i)))
                    .flatMap(ItemFormLayoutGroupsRenderTest::tree));
        }
        return Stream.concat(Stream.of(root), root.getChildren().flatMap(ItemFormLayoutGroupsRenderTest::tree));
    }
}
