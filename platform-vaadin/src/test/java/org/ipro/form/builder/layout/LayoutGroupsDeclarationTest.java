package org.ipro.form.builder.layout;

import jakarta.persistence.Entity;
import jakarta.persistence.ManyToOne;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.LookupService;
import org.ipro.form.FieldFactory;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.builder.FormFor;
import org.ipro.form.builder.ListFormCustomization;
import org.ipro.form.builder.ListFormCustomizationRegistrar;
import org.ipro.form.builder.ListFormVariants;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.registry.EmbeddedQueryListFactory;
import org.ipro.form.registry.FormRegistry;
import org.ipro.metadata.HasDisplayName;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.ipro.metadata.annotation.Lookup;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.metadata.annotation.TableSections;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * LG-02: контракт DSL описания групп, {@code dock}, разделителей, {@code fields(...)}
 * и {@code gridOnly()} в карточке и деталях списка — без создания UI-компонентов.
 */
class LayoutGroupsDeclarationTest {

    @Entity
    @EntityMetadata(itemFormTitle = "Справочник", listFormTitle = "Справочники")
    public static class Workshop extends BaseEntity implements HasDisplayName {
        @FieldMetadata(order = 10) String code;
        @FieldMetadata(order = 20) String name;
        @Override public String getDisplayName() { return name; }
    }

    @Entity
    @EntityMetadata(itemFormTitle = "Накладная", listFormTitle = "Накладные")
    @TableSections({RowA.class, RowB.class})
    public static class Doc extends BaseEntity {
        @FieldMetadata(order = 10) String number;
        @FieldMetadata(order = 20) LocalDate date;
        @FieldMetadata(order = 30) String journal;
        @ManyToOne @Lookup(entity = Workshop.class) @FieldMetadata(order = 40) Workshop receivingWorkshop;
        @ManyToOne @Lookup(entity = Workshop.class) @FieldMetadata(order = 50) Workshop transferringWorkshop;
        @FieldMetadata(order = 60) String comment;
    }

    @TableSectionMetadata(parentEntity = Doc.class, parentField = "doc", title = "Материалы")
    public static class RowA extends BaseEntity {
        Doc doc;
        @FieldMetadata String title;
    }

    @TableSectionMetadata(parentEntity = Doc.class, parentField = "doc", title = "Операции")
    public static class RowB extends BaseEntity {
        Doc doc;
        @FieldMetadata String title;
    }

    private final MetadataResolver metadata = new MetadataResolver();

    private Layout docLayout() {
        return new Layout(metadata.resolve(Doc.class), "TestDocForm");
    }

    private static List<String> fieldOrder(ItemFormLayout layout) {
        var result = new ArrayList<String>();
        LayoutTree.walk(layout, node -> {
            if (node instanceof FieldNode field) result.add(field.fieldName());
        });
        return result;
    }

    // --- 1. Groups, modes, fields(...), remainingFields() and §2 examples ---

    @Test
    void horizontalModesDefaultFillExplicitCompactNestedIndependenceAndFieldsExpansion() {
        var l = docLayout();
        l.of(
                l.horizontal("header", l.field("number"), l.field("date")).compact(),
                l.field("journal"),
                l.horizontal(l.fields("receivingWorkshop", "transferringWorkshop")).fill(),
                l.horizontal(
                        l.vertical(l.field("comment")).setTitle("Примечание"),
                        l.vertical(l.remainingFields())
                )
        );
        l.expandRemaining();
        var adjust = new FormAdjust(l);
        adjust.element("receivingWorkshop").setWidth("20em");
        var compiled = l.compile();

        assertThat(fieldOrder(compiled)).containsExactly(
                "number", "date", "journal", "receivingWorkshop", "transferringWorkshop", "comment");

        var first = (ElementNode) compiled.nodes().get(0);
        assertThat(first.id()).isEqualTo("header");
        assertThat(first.syntheticId()).isFalse();
        assertThat(((GroupNode) first.content()).horizontalMode()).isEqualTo(GroupNode.HorizontalMode.COMPACT);

        var third = (ElementNode) compiled.nodes().get(2);
        assertThat(third.id()).isEqualTo("$horizontal:1");
        assertThat(third.syntheticId()).isTrue();
        assertThat(((GroupNode) third.content()).horizontalMode()).isEqualTo(GroupNode.HorizontalMode.FILL);

        // Default horizontal without modifier is FILL.
        var fourth = (ElementNode) compiled.nodes().get(3);
        assertThat(fourth.id()).isEqualTo("$horizontal:2");
        assertThat(((GroupNode) fourth.content()).horizontalMode()).isEqualTo(GroupNode.HorizontalMode.FILL);
    }

    @Test
    void syntheticIdsAreDeterministicAcrossIndependentDescriptionsAndHiddenFromAdjust() {
        var first = docLayout();
        first.of(first.horizontal(first.vertical(first.field("number"))), first.dock().main(first.field("date")));
        first.expandRemaining();
        var compiledFirst = first.compile();

        var second = docLayout();
        second.of(second.horizontal(second.vertical(second.field("number"))), second.dock().main(second.field("date")));
        second.expandRemaining();
        var compiledSecond = second.compile();

        var idsFirst = new ArrayList<String>();
        var idsSecond = new ArrayList<String>();
        LayoutTree.walk(compiledFirst, n -> { if (n instanceof ElementNode e) idsFirst.add(e.id() + ":" + e.syntheticId()); });
        LayoutTree.walk(compiledSecond, n -> { if (n instanceof ElementNode e) idsSecond.add(e.id() + ":" + e.syntheticId()); });
        assertThat(idsFirst).isEqualTo(idsSecond)
                .contains("$horizontal:1:true", "$vertical:1:true", "$dock:1:true");

        var adjust = new FormAdjust(second);
        assertThatThrownBy(() -> adjust.element("$horizontal:1")).hasMessageContaining("Anonymous container");
        assertThatThrownBy(() -> adjust.element("$dock:1")).hasMessageContaining("Anonymous container");
    }

    @Test
    void horizontalModeAndGridOnlyRejectedOnOtherElementKinds() {
        var l = docLayout();
        assertThatThrownBy(() -> l.vertical().compact()).hasMessageContaining("horizontal");
        assertThatThrownBy(() -> l.vertical().fill()).hasMessageContaining("horizontal");
        assertThatThrownBy(() -> l.field("number").compact()).hasMessageContaining("horizontal");
        assertThatThrownBy(() -> l.dock().fill()).hasMessageContaining("horizontal");
        assertThatThrownBy(() -> l.field("number").gridOnly()).hasMessageContaining("list");
        assertThatThrownBy(() -> l.horizontal().gridOnly()).hasMessageContaining("list");
        assertThatThrownBy(() -> l.dock().gridOnly()).hasMessageContaining("list");
    }

    @Test
    void fieldsPlaceholderRejectsEmptyDuplicatesUnknownAndAnyConfiguration() {
        var l = docLayout();
        assertThatThrownBy(l::fields).hasMessageContaining("at least one");
        assertThatThrownBy(() -> l.fields("number", "number")).hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> l.fields("number").setWidth("10em")).hasMessageContaining("adjust");
        assertThatThrownBy(() -> l.fields("number").setVisible(false)).hasMessageContaining("adjust");
        assertThatThrownBy(() -> l.fields("number").setReadOnly(true)).hasMessageContaining("adjust");

        l.of(l.fields("unknownField"));
        assertThatThrownBy(l::expandRemaining).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void remainingFieldsForbiddenDirectlyInHorizontalAndDockMainEvenWhenZeroFieldsRemain() {
        var inHorizontal = docLayout();
        inHorizontal.of(
                inHorizontal.fields("number", "date", "journal", "receivingWorkshop", "transferringWorkshop", "comment"),
                inHorizontal.horizontal(inHorizontal.remainingFields())
        );
        assertThatThrownBy(inHorizontal::expandRemaining).hasMessageContaining("horizontal");

        var inDockMain = docLayout();
        inDockMain.of(inDockMain.dock("d").main(inDockMain.remainingFields()));
        assertThatThrownBy(inDockMain::expandRemaining).hasMessageContaining("dock.main");

        var fieldsInDockMain = docLayout();
        fieldsInDockMain.of(fieldsInDockMain.dock("d").main(fieldsInDockMain.fields("number", "date")));
        assertThatThrownBy(fieldsInDockMain::expandRemaining).hasMessageContaining("dock.main");
    }

    @Test
    void remainingFieldsAllowedInNestedVerticalInsideHorizontalAndRemovedFieldDoesNotReturn() {
        var l = docLayout();
        l.of(
                l.horizontal(l.vertical(l.remainingFields().except("comment"))),
                l.field("comment")
        );
        l.expandRemaining();
        new FormAdjust(l).element("journal").remove();
        var compiled = l.compile();
        assertThat(fieldOrder(compiled)).containsExactly("number", "date", "receivingWorkshop", "transferringWorkshop", "comment");
    }

    // --- 2. Dock validation ---

    @Test
    void dockRejectsMissingMainDuplicatesEmptyAreasDirectAddAndBrokenMainAfterAdjust() {
        var l = docLayout();
        assertThatThrownBy(() -> l.dock("d").add(l.field("number"))).hasMessageContaining("top");
        assertThatThrownBy(() -> l.dock("d").top()).hasMessageContaining("at least one");
        assertThatThrownBy(() -> l.dock("d").bottom()).hasMessageContaining("at least one");
        assertThatThrownBy(() -> l.dock("d").main(null)).hasMessageContaining("non-null");
        assertThatThrownBy(() -> l.dock("d").top(l.field("number")).top(l.field("date"))).hasMessageContaining("only once");
        assertThatThrownBy(() -> l.dock("d").main(l.field("number")).main(l.field("date"))).hasMessageContaining("only once");
        assertThatThrownBy(() -> l.dock("d").bottom(l.field("number")).bottom(l.field("date"))).hasMessageContaining("only once");

        var missingMain = docLayout();
        missingMain.of(missingMain.dock("d").top(missingMain.field("number")));
        assertThatThrownBy(missingMain::expandRemaining).hasMessageContaining("main");

        var removedMain = docLayout();
        removedMain.of(removedMain.dock("d").top(removedMain.field("number")).main(removedMain.field("date")));
        removedMain.expandRemaining();
        new FormAdjust(removedMain).element("date").remove();
        assertThatThrownBy(removedMain::compile).hasMessageContaining("main");

        var siblingInMain = docLayout();
        siblingInMain.of(siblingInMain.dock("d").top(siblingInMain.field("number")).main(siblingInMain.field("date")));
        siblingInMain.expandRemaining();
        assertThatThrownBy(() -> new FormAdjust(siblingInMain).element("number").placeAfter("date"))
                .hasMessageContaining("dock.main");
    }

    // --- 3. Split validation, boundaries 9/10/90/91, pane addresses ---

    @Test
    void splitBoundariesDirectionsPanesAndStructuralPaneAddressing() {
        var l = docLayout();
        assertThatThrownBy(() -> l.horizontalSplit(9)).hasMessageContaining("10");
        assertThatThrownBy(() -> l.horizontalSplit(91)).hasMessageContaining("90");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).setPosition(9)).hasMessageContaining("10");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).setPosition(91)).hasMessageContaining("90");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).top(l.field("number"))).hasMessageContaining("verticalSplit");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).bottom(l.field("number"))).hasMessageContaining("verticalSplit");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).add(l.field("number"))).hasMessageContaining("left");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).left()).hasMessageContaining("at least one");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).right()).hasMessageContaining("at least one");
        assertThatThrownBy(() -> l.horizontalSplit("s", 50).left(l.field("number")).left(l.field("date"))).hasMessageContaining("only once");
        assertThatThrownBy(() -> l.field("number").setPosition(50)).hasMessageContaining("splits");
        assertThatThrownBy(() -> l.horizontal().setHeight("300px")).hasMessageContaining("splits");

        var missingRight = docLayout();
        missingRight.of(missingRight.horizontalSplit("s", 50).left(missingRight.field("number")));
        assertThatThrownBy(missingRight::expandRemaining).hasMessageContaining("left(...) and right(...)");

        // Boundaries 10 and 90 are accepted, setHeight works on split, placeInto("main:left") moves into pane.
        var valid = docLayout();
        valid.of(
                valid.field("journal"),
                valid.horizontalSplit("main", 10)
                        .setHeight("320px")
                        .left(valid.field("number"))
                        .right(valid.field("date"))
        );
        valid.expandRemaining();
        var adjust = new FormAdjust(valid);
        adjust.element("main").setPosition(90);
        adjust.element("journal").placeInto("main:left");

        assertThatThrownBy(() -> adjust.element("journal").placeInto("main")).hasMessageContaining("main:left");
        assertThatThrownBy(() -> adjust.element("journal").placeInto("main:top")).hasMessageContaining("horizontal");
        assertThatThrownBy(() -> adjust.element("main:left")).hasMessageContaining("placeInto");
        assertThatThrownBy(() -> adjust.element("journal").placeBefore("main:left")).hasMessageContaining("placeInto");
        assertThatThrownBy(() -> adjust.element("journal").placeAfter("main:right")).hasMessageContaining("placeInto");

        var compiled = valid.compile();
        var splitWrapper = (ElementNode) compiled.nodes().getFirst();
        var splitNode = (SplitNode) splitWrapper.content();
        assertThat(splitNode.position()).isEqualTo(90);
        assertThat(splitNode.height()).isEqualTo("320px");
        assertThat(fieldOrder(new ItemFormLayout(splitNode.first()))).containsExactly("number", "journal");
        assertThat(fieldOrder(new ItemFormLayout(splitNode.second()))).containsExactly("date");
    }

    @Test
    void splitPaneBecomingEmptyAfterRemainingFieldsExpansionStillCompiles() {
        var l = docLayout();
        l.of(l.horizontalSplit("main", 50)
                .left(l.remainingFields())
                .right(l.fields("number", "date", "journal", "receivingWorkshop", "transferringWorkshop", "comment")));
        l.expandRemaining();
        var compiled = l.compile();
        var split = (SplitNode) ((ElementNode) compiled.nodes().getFirst()).content();
        assertThat(split.first()).isEmpty();
        assertThat(split.second()).hasSize(6);
    }

    @Test
    void verticalSplitIsNotPublishedOnCardLayoutAndDirectVerticalSplitNodeIsRejectedInItemForm() {
        assertThat(Layout.class.getMethods())
                .extracting(java.lang.reflect.Method::getName)
                .doesNotContain("verticalSplit");

        var fieldsFactory = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));
        var illegalTree = new ItemFormLayout(List.of(
                new SplitNode("vs", null, GroupOrientation.VERTICAL, 50, null,
                        List.of(new FieldNode("number")), List.of(new FieldNode("date")))));
        assertThatThrownBy(() -> new ItemForm<Doc>(metadata.resolve(Doc.class), fieldsFactory, illegalTree))
                .hasMessageContaining("Vertical split");
    }

    // --- 4. General invariants: duplicates, collisions, foreign owner, cycles, reuse, group readOnly ---

    @Test
    void rejectsDuplicatesPaneAddressCollisionsForeignOwnerCyclesReuseAndGroupReadOnly() {
        var dup = docLayout();
        dup.of(dup.horizontal("g"), dup.vertical("g"));
        assertThatThrownBy(dup::expandRemaining).hasMessageContaining("Duplicate");

        var collision = docLayout();
        collision.of(
                collision.horizontalSplit("main", 50).left(collision.field("number")).right(collision.field("date")),
                collision.vertical("main:left")
        );
        assertThatThrownBy(collision::expandRemaining).hasMessageContaining("main:left");

        var foreign = docLayout();
        var other = docLayout();
        foreign.of(other.field("number"));
        assertThatThrownBy(foreign::expandRemaining).hasMessageContaining("another layout");

        var reused = docLayout();
        var shared = reused.field("number");
        reused.of(reused.vertical(shared), reused.vertical(shared));
        assertThatThrownBy(reused::expandRemaining).hasMessageContaining("reused");

        var cycle = docLayout();
        cycle.of(cycle.vertical("outer", cycle.vertical("inner", cycle.field("number"))));
        cycle.expandRemaining();
        assertThatThrownBy(() -> new FormAdjust(cycle).element("outer").placeInto("inner"))
                .hasMessageContaining("Cyclic");

        var ro = docLayout();
        assertThatThrownBy(() -> ro.horizontal().setReadOnly(true)).hasMessageContaining("readOnly");
        assertThatThrownBy(() -> ro.vertical().setReadOnly(false)).hasMessageContaining("readOnly");
        assertThatThrownBy(() -> ro.dock().setReadOnly(true)).hasMessageContaining("readOnly");
        assertThatThrownBy(() -> ro.horizontalSplit(50).setReadOnly(true)).hasMessageContaining("readOnly");
        assertThatThrownBy(() -> ro.panel("p").setReadOnly(true)).hasMessageContaining("readOnly");
    }

    // --- 5. ListDetailLayout: verticalSplit, horizontalSplit, dock, groups, gridOnly, registrar ---

    @Test
    void detailLayoutSupportsVerticalSplitDockGroupsAndGridOnlyWhileRejectingCardNodes() {
        var detail = ListDetailLayout.describe(metadata.resolve(Workshop.class), d -> d.of(
                d.verticalSplit("workshopDetails", 55)
                        .top(d.list("incoming-list", Doc.class).setFilter("receivingWorkshop", d.current()))
                        .bottom(d.queryList("receipts-list", "workshop.receipts")
                                .setParameter("workshop", d.current())
                                .gridOnly())
        ));

        var splitWrapper = (ElementNode) detail.nodes().getFirst();
        var split = (SplitNode) splitWrapper.content();
        assertThat(split.orientation()).isEqualTo(GroupOrientation.VERTICAL);
        assertThat(split.position()).isEqualTo(55);
        var topList = (EmbeddedListNode) ((ElementNode) split.first().getFirst()).content();
        var bottomQuery = (QueryListNode) ((ElementNode) split.second().getFirst()).content();
        assertThat(topList.gridOnly()).isFalse();
        assertThat(bottomQuery.gridOnly()).isTrue();

        // Registrar validates nested queryList inside verticalSplit at startup.
        var queryFactory = mock(EmbeddedQueryListFactory.class);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("queryFactory", queryFactory);
        ListFormCustomization config = new ListFormCustomization() {
            @Override public Class<?> entityClass() { return Workshop.class; }
            @Override public void configure(ListFormVariants variants) {
                variants.detail(d -> d.of(
                        d.dock("d").main(
                                d.horizontal(
                                        d.verticalSplit("vs", 50)
                                                .top(d.list("inc", Doc.class).setFilter("receivingWorkshop", d.current()).gridOnly())
                                                .bottom(d.queryList("rec", "workshop.receipts").setParameter("workshop", d.current()).gridOnly())
                                ).compact()
                        )
                ));
            }
        };
        var registrar = new ListFormCustomizationRegistrar(new FormRegistry(), List.of(config), metadata);
        registrar.setBeanFactory(beans);
        registrar.afterPropertiesSet();
        registrar.afterSingletonsInstantiated();
        verify(queryFactory, times(1)).validate(any(QueryListNode.class), eq(Workshop.class));

        // Direct construction of ListDetailLayout with card-only nodes is rejected.
        assertThatThrownBy(() -> new ListDetailLayout(ListDetailLayout.Placement.BOTTOM,
                List.of(new GroupNode(GroupOrientation.VERTICAL, List.of(new FieldNode("name"))))))
                .hasMessageContaining("List detail accepts only");

        // Wrong direction in verticalSplit is rejected.
        assertThatThrownBy(() -> ListDetailLayout.describe(metadata.resolve(Workshop.class), d -> d.of(
                d.verticalSplit("bad", 50).left(d.list("inc", Doc.class))
        ))).hasMessageContaining("horizontalSplit");
    }

    // --- 6. Renderers fail explicitly on unimplemented LG-06 SplitNode (no silent skip) ---

    @Test
    void itemFormRejectsRenderingUnimplementedSplitNodeExplicitly() {
        var fieldsFactory = new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class));
        var splitTree = new ItemFormLayout(List.of(
                new SplitNode("s", null, GroupOrientation.HORIZONTAL, 50, null,
                        List.of(new FieldNode("number")), List.of(new FieldNode("date")))));
        assertThatThrownBy(() -> new ItemForm<Doc>(metadata.resolve(Doc.class), fieldsFactory, splitTree))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("SplitNode");
    }
}
