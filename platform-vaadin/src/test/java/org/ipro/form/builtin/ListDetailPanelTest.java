package org.ipro.form.builtin;

import com.vaadin.flow.component.*;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.tabs.TabSheet;
import jakarta.persistence.ManyToOne;
import org.ipro.crud.BaseEntity;
import org.ipro.filtergrid.jpa.JpaFilterGrid;
import org.ipro.form.builder.layout.*;
import org.ipro.form.registry.*;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.*;
import org.junit.jupiter.api.*;
import org.springframework.data.domain.Page;
import java.util.*;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListDetailPanelTest {
    @EntityMetadata public static class Parent extends BaseEntity { @FieldMetadata String name; }
    @EntityMetadata public static class Child extends BaseEntity { @ManyToOne @FieldMetadata Parent parent; }
    private final MetadataResolver metadata = new MetadataResolver();
    private final UI ui = new UI();
    private final List<ListForm<Child, Long>> lists = new ArrayList<>();
    private final List<Content> queries = new ArrayList<>();
    private boolean allowed = true;
    private final EmbeddedListFactory entities = new EmbeddedListFactory() {
        public boolean canRead(Class<?> type) { return allowed; }
        public ListForm<?, ?> create(Class<? extends IdentifiableEntity<Long>> type, String variant, Map<String, Object> bindings) {
            var grid = new JpaFilterGrid<Child>(Child.class, (spec, page) -> Page.empty(page));
            var list = new ListForm<Child, Long>(metadata.resolve(Child.class), grid);
            list.setOpeningContextFilters(bindings); lists.add(list); return list;
        }
    };
    private final EmbeddedQueryListFactory queryFactory = new EmbeddedQueryListFactory() {
        public void validate(QueryListNode node, Class<?> type) { node.sourceTypes(type); }
        public boolean canRead(String key) { return allowed; }
        public Set<String> requiredParameters(String key) { return Set.of("owner"); }
        public EmbeddedListContent create(QueryListNode node, Map<String, Object> bindings) {
            var value = new Content(); value.setBindings(bindings); queries.add(value); return value;
        }
    };
    private static class Content implements EmbeddedListContent {
        final Div component = new Div();
        final List<Map<String, Object>> bindings = new ArrayList<>();
        boolean readOnly;
        public Component component() { return component; }
        public void setBindings(Map<String, Object> values) { bindings.add(Map.copyOf(values)); }
        public void setReadOnly(boolean value) { readOnly = value; }
    }
    @BeforeEach void attachUi() {
        var session = mock(com.vaadin.flow.server.VaadinSession.class, RETURNS_DEEP_STUBS);
        when(session.getErrorHandler()).thenReturn(null);
        ui.getInternals().setSession(session); UI.setCurrent(ui);
    }
    @AfterEach void clear() {
        // Remove the owner first: Vaadin tooltip detach listeners also remove UI siblings.
        ui.getChildren().filter(component -> component instanceof ListDetailPanel || component instanceof ListForm)
                .toList().forEach(ui::remove);
        UI.setCurrent(null);
    }
    private Parent parent(long id) { var value = new Parent(); value.setId(id); return value; }
    private FormContext context() {
        return FormContext.builder(Parent.class).embeddedListFactory(entities).embeddedQueryListFactory(queryFactory).build();
    }
    private ListDetailLayout definition() {
        return ListDetailLayout.describe(metadata.resolve(Parent.class), l -> l.of(l.tabs("detail-tabs").add(
                l.tab("entities").add(l.list("children", Child.class).setFilter("parent", l.current())),
                l.tab("query").add(l.queryList("rows", "test.rows").setParameter("owner", l.current())))));
    }
    private ListDetailPanel panel() { var panel = new ListDetailPanel(definition(), context()); ui.add(panel); flush(); return panel; }
    private void flush() { ui.getInternals().getStateTree().runExecutionsBeforeClientResponse(); }
    private TabSheet tabs(Component root) { return tree(root).filter(TabSheet.class::isInstance).map(TabSheet.class::cast).findFirst().orElseThrow(); }
    private Stream<Component> tree(Component root) {
        Stream<Component> children = root instanceof TabSheet sheet
                ? java.util.stream.IntStream.range(0, sheet.getTabCount()).mapToObj(i -> sheet.getComponent(sheet.getTabAt(i)))
                : root.getChildren();
        return Stream.concat(Stream.of(root), children.flatMap(this::tree));
    }

    @Test void emptySelectionAndHiddenTabDoNotConstructListsAndRapidChangesUseOnlyTheLastRow() {
        var panel = panel();
        assertThat(panel.getElement().getTextRecursively()).contains("Выберите строку");
        assertThat(lists).isEmpty(); assertThat(queries).isEmpty();
        panel.select(parent(1)); panel.select(parent(2)); var last = parent(3); panel.select(last);
        assertThat(lists).isEmpty(); flush();
        assertThat(lists).singleElement().satisfies(list -> assertThat(list.getOpeningContextFilters()).containsEntry("parent", last));
        assertThat(queries).isEmpty();
        tabs(panel).setSelectedIndex(1); flush();
        assertThat(queries).singleElement().satisfies(query -> assertThat(query.bindings.getFirst()).containsEntry("owner", last));
    }
    @Test void selectionChangesReuseBothFormsAndClearTheirPreviousChildSelection() {
        var panel = panel(); panel.select(parent(1)); flush();
        var list = lists.getFirst(); var child = new Child(); child.setId(10L); list.getGrid().select(child);
        tabs(panel).setSelectedIndex(1); flush(); var query = queries.getFirst();
        var other = parent(2); panel.select(other); flush();
        assertThat(lists).containsExactly(list); assertThat(queries).containsExactly(query);
        assertThat(list.getOpeningContextFilters()).containsEntry("parent", other);
        assertThat(list.getSelectedItem()).isNull();
        assertThat(query.bindings.getLast()).containsEntry("owner", other);
        panel.select(null); flush();
        assertThat(query.component.getParent()).isEmpty(); assertThat(list.getParent()).isEmpty();
    }
    @Test void detachDiscardsResultsAndRevokedAccessHidesTabsWithoutCreatingAReplacement() {
        var panel = panel(); panel.select(parent(1)); flush(); var original = lists.getFirst();
        allowed = false; panel.select(parent(2)); flush();
        assertThat(original.getParent()).isEmpty(); assertThat(tabs(panel).isVisible()).isFalse();
        assertThat(lists).hasSize(1); assertThat(queries).isEmpty();
        allowed = true; panel.select(parent(3)); flush();
        var latest = lists.getLast(); ui.remove(panel);
        assertThat(latest.getParent()).isEmpty();
    }
    @Test void detailWorksThroughOrdinaryListSelectionAndKeepsTheFilterPanelAboveTheSplit() {
        var grid = new JpaFilterGrid<Parent>(Parent.class, (spec, page) -> Page.empty(page));
        var master = new ListForm<Parent, Long>(metadata.resolve(Parent.class), grid);
        master.configureDetail(definition(), context()); ui.add(master); flush();
        var selected = parent(1); master.getGrid().select(selected); flush();
        assertThat(lists).hasSize(1);
        var split = master.getChildren().filter(com.vaadin.flow.component.splitlayout.SplitLayout.class::isInstance).findFirst().orElseThrow();
        var filters = master.getFilterPanel();
        assertThat(master.indexOf(filters)).isLessThan(master.indexOf(split));
        master.refresh(); flush();
        assertThat(master.getSelectedItem()).isNull(); assertThat(lists.getFirst().getParent()).isEmpty();
    }
    @Test void readOnlyStateReachesRetainedChildrenAndRightPlacementIsExplicit() {
        var panel = panel(); panel.setReadOnly(true); panel.select(parent(1)); flush();
        assertThat(lists.getFirst().isReadOnly()).isTrue();
        tabs(panel).setSelectedIndex(1); flush(); assertThat(queries.getFirst().readOnly).isTrue();
        panel.setReadOnly(false); assertThat(queries.getFirst().readOnly).isFalse();
        assertThat(ListDetailLayout.describe(metadata.resolve(Parent.class), l -> {
            l.placement(ListDetailLayout.Placement.RIGHT);
            return l.of(l.list("children", Child.class).setFilter("parent", l.current()));
        }).placement()).isEqualTo(ListDetailLayout.Placement.RIGHT);
    }

    @Test void nestedDetailsRecoverAfterDenialAndHiddenListsNeverOpen() {
        var layout = ListDetailLayout.describe(metadata.resolve(Parent.class), d -> d.of(
                d.tabs("tabs").add(
                        d.tab("allowed").add(d.dock("nested").main(d.vertical("group",
                                d.list("children", Child.class).setFilter("parent", d.current())).setTitle("Rows"))),
                        d.tab("hidden").add(d.horizontal("disabled",
                                d.queryList("query", "test.rows").setParameter("owner", d.current())).setVisible(false)))));
        allowed = false;
        var panel = new ListDetailPanel(layout, context());
        ui.add(panel);
        panel.select(parent(1));
        flush();
        var sheet = tabs(panel);
        assertThat(sheet.isVisible()).isFalse();
        assertThat(lists).isEmpty();
        allowed = true;
        panel.select(parent(2));
        flush();
        assertThat(sheet.isVisible()).isTrue();
        assertThat(sheet.getTabAt(1).isVisible()).isFalse();
        assertThat(lists).hasSize(1);
        assertThat(queries).isEmpty();
        panel.select(null);
        assertThat(panel.getChildren().findFirst().orElseThrow().isVisible()).isTrue();
        assertThat(lists.getFirst().getParent()).isEmpty();
    }

    @Test void detailRendersGroupsNestedDockAndGridOnlyAndActivatesBothVisibleLists() {
        var layout = ListDetailLayout.describe(metadata.resolve(Parent.class), d -> d.of(
                d.dock("detail-dock").main(
                        d.horizontal(
                                d.list("children", Child.class).setFilter("parent", d.current()).gridOnly(),
                                d.queryList("rows", "test.rows").setParameter("owner", d.current()).gridOnly()
                        ).fill()
                )
        ));
        var panel = new ListDetailPanel(layout, context());
        ui.add(panel);
        flush();

        assertThat(lists).isEmpty();
        assertThat(queries).isEmpty();

        var selected = parent(7);
        panel.select(selected);
        flush();

        assertThat(lists).singleElement().satisfies(list -> {
            assertThat(list.isGridOnly()).isTrue();
            assertThat(list.getOpeningContextFilters()).containsEntry("parent", selected);
        });
        assertThat(queries).singleElement().satisfies(query ->
                assertThat(query.bindings.getFirst()).containsEntry("owner", selected));
        assertThat(tree(panel).filter(org.ipro.form.FormDock.class::isInstance)).hasSize(1);
    }
}
