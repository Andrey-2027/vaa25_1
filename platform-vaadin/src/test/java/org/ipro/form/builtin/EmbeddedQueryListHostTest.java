package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.tabs.TabSheet;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.LookupService;
import org.ipro.form.FieldFactory;
import org.ipro.form.SelectionFormAssembler;
import org.ipro.form.builder.layout.*;
import org.ipro.form.registry.EmbeddedListContent;
import org.ipro.form.registry.EmbeddedQueryListFactory;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class EmbeddedQueryListHostTest {
    @EntityMetadata public static class Parent extends BaseEntity {
        @FieldMetadata private String name;
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }
    static class Card extends ItemForm<Parent> {
        @Override protected ItemFormLayout layout(Layout l) {
            return l.of(l.tabs("tabs").add(l.tab("main").add(l.remainingFields()),
                    l.tab("query").add(l.queryList("rows", "test.rows").setVariant("by-parent")
                            .setParameter("owner", l.self()).setParameter("name", l.value("name")))));
        }
    }
    private final UI ui = new UI();
    private final List<Content> created = new ArrayList<>();
    private boolean allowed = true;
    private Set<String> required = Set.of("owner");
    private final EmbeddedQueryListFactory factory = new EmbeddedQueryListFactory() {
        public void validate(QueryListNode node, Class<?> parent) { node.sourceTypes(parent); }
        public boolean canRead(String key) { return allowed; }
        public Set<String> requiredParameters(String key) { return required; }
        public EmbeddedListContent create(QueryListNode node, Map<String, Object> bindings) {
            var content = new Content(bindings); created.add(content); return content;
        }
    };
    private static final class Content implements EmbeddedListContent {
        final Div component = new Div();
        final List<Map<String, Object>> bindings = new ArrayList<>();
        Content(Map<String, Object> values) { setBindings(values); }
        public Component component() { return component; }
        public void setBindings(Map<String, Object> values) { bindings.add(new LinkedHashMap<>(values)); }
        public void setReadOnly(boolean value) { }
    }
    private Card card() {
        UI.setCurrent(ui);
        var session = org.mockito.Mockito.mock(com.vaadin.flow.server.VaadinSession.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.when(session.getErrorHandler()).thenReturn(null);
        ui.getInternals().setSession(session);
        var card = new Card(); card.setEmbeddedQueryListFactory(factory);
        card.buildDescription(new MetadataResolver().resolve(Parent.class),
                new FieldFactory(mock(LookupService.class), mock(SelectionFormAssembler.class)));
        return card;
    }
    private static Parent parent(long id, String name) {
        var parent = new Parent(); parent.setId(id); parent.setName(name); return parent;
    }
    private static Stream<Component> tree(Component component) {
        return Stream.concat(Stream.of(component), component.getChildren().flatMap(EmbeddedQueryListHostTest::tree));
    }
    private static TabSheet tabs(Card card) { return tree(card).filter(TabSheet.class::isInstance).map(TabSheet.class::cast).findFirst().orElseThrow(); }
    @AfterEach void cleanup() { ui.removeAll(); UI.setCurrent(null); }

    @Test void hiddenTabDoesNotCreateOrReadAndRepeatedOpeningKeepsTheInstance() {
        var card = card(); card.setEntity(parent(1, "A")); ui.add(card);
        assertThat(created).isEmpty();
        tabs(card).setSelectedIndex(1);
        assertThat(created).hasSize(1);
        assertThat(created.getFirst().bindings.getFirst()).containsEntry("owner", card.peekEntity()).containsEntry("name", "A");
        tabs(card).setSelectedIndex(0); tabs(card).setSelectedIndex(1);
        assertThat(created).hasSize(1); assertThat(card.isDirty()).isFalse();
    }
    @Test void firstSaveActivatesTheListAndAnotherParentDiscardsTheOldComponent() {
        var card = card(); card.initializeNewEntity(Map.of("name", "New")); ui.add(card); tabs(card).setSelectedIndex(1);
        assertThat(created).isEmpty();
        var saved = parent(1, "New");
        card.applySavedState(() -> { card.applyPersistedEntity(saved); card.commitSnapshot(); });
        assertThat(created).hasSize(1);
        var original = created.getFirst();
        card.setEntity(parent(2, "Other"));
        assertThat(created).hasSize(2);
        assertThat(original.component.getParent()).isEmpty();
        assertThat(card.isDirty()).isFalse();
    }
    @Test void boundFieldChangesUpdateTheExistingListAndKeepTheParentObjectUnwritten() {
        var card = card(); var parent = parent(1, "A"); card.setEntity(parent); ui.add(card); tabs(card).setSelectedIndex(1);
        card.getEntityField("name", String.class).setValue("B");
        assertThat(created).hasSize(1);
        assertThat(created.getFirst().bindings.getLast()).containsEntry("name", "B");
        assertThat(parent.getName()).isEqualTo("A");
    }
    @Test void missingRequiredSourceWaitsAndRevokedAccessHidesAndDiscardsTheList() {
        required = Set.of("owner", "name");
        var card = card(); card.setEntity(parent(1, "")); ui.add(card); tabs(card).setSelectedIndex(1);
        assertThat(created).isEmpty();
        card.getEntityField("name", String.class).setValue("Ready");
        assertThat(created).hasSize(1);
        var component = created.getFirst().component;
        allowed = false; card.setEntity(parent(1, "Ready"));
        assertThat(tabs(card).getTabAt(1).isVisible()).isFalse();
        assertThat(component.getParent()).isEmpty();
    }
    @Test void layoutRejectsSourcesMissingFromTheFormBeforeAnyListCreation() {
        var metadata = new MetadataResolver().resolve(Parent.class);
        var layout = new Layout(metadata);
        layout.of(layout.queryList("rows", "test.rows").setParameter("name", layout.value("name")));
        assertThatThrownBy(layout::compile).hasMessageContaining("not bound");
        assertThat(created).isEmpty();
    }
}
