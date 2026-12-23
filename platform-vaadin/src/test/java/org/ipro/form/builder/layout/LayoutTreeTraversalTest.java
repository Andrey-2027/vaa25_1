package org.ipro.form.builder.layout;

import com.vaadin.flow.component.textfield.TextField;
import jakarta.persistence.Entity;
import jakarta.persistence.ManyToOne;
import org.ipro.crud.BaseEntity;
import org.ipro.form.builder.External;
import org.ipro.form.builder.FormFor;
import org.ipro.form.builder.ValueType;
import org.ipro.form.builtin.ItemForm;
import org.ipro.metadata.HasDisplayName;
import org.ipro.metadata.MetadataResolver;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.ipro.metadata.annotation.Lookup;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LG-02: единый исчерпывающий обход {@link LayoutTree} и паритет зависимостей чтения
 * между плоской и вложенной декларациями (без создания UI-компонентов).
 */
class LayoutTreeTraversalTest {

    @Entity
    @EntityMetadata
    public static class Leaf extends BaseEntity implements HasDisplayName {
        @FieldMetadata String name;
        @Override public String getDisplayName() { return name; }
    }

    @Entity
    @EntityMetadata
    public static class Target extends BaseEntity implements HasDisplayName {
        @FieldMetadata String name;
        @ManyToOne @FieldMetadata Leaf leaf;
        public Leaf getLeaf() { return leaf; }
        @Override public String getDisplayName() { return name; }
    }

    @Entity
    @EntityMetadata
    public static class Root extends BaseEntity {
        @FieldMetadata(order = 10) String code;
        @ManyToOne @Lookup(entity = Target.class) @FieldMetadata(order = 20) Target target;
        @ManyToOne @Lookup(entity = Leaf.class) @FieldMetadata(order = 30) Leaf leaf;
    }

    private final MetadataResolver metadata = new MetadataResolver();

    @FormFor(Root.class)
    static class FlatCard extends ItemForm<Root> {
        final External<Root, String, TextField> extra =
                this.<String, TextField>external("extra", ValueType.of(String.class), () -> {
                    throw new AssertionError("No UI at describe time");
                }).bind(r -> "", (r, v) -> { }).readPaths("target.leaf.name");

        @Override
        protected ItemFormLayout layout(Layout l) {
            return l.of(
                    l.field("code"),
                    l.field("target").setLookupPaths("leaf.name"),
                    l.field("leaf").setFillFrom("target.leaf"),
                    l.display("target.name"),
                    extra.element(l)
            );
        }
    }

    @FormFor(value = Root.class, variant = "nested")
    static class NestedCard extends ItemForm<Root> {
        final External<Root, String, TextField> extra =
                this.<String, TextField>external("extra", ValueType.of(String.class), () -> {
                    throw new AssertionError("No UI at describe time");
                }).bind(r -> "", (r, v) -> { }).readPaths("target.leaf.name");

        @Override
        protected ItemFormLayout layout(Layout l) {
            return l.of(
                    l.dock("doc")
                            .top(
                                    l.horizontal("row",
                                            l.vertical(l.field("code")),
                                            l.vertical(l.field("target").setLookupPaths("leaf.name"))
                                    ).fill()
                            )
                            .main(
                                    l.horizontalSplit("split", 40)
                                            .left(l.field("leaf").setFillFrom("target.leaf"))
                                            .right(l.tabs("details").add(
                                                    l.tab("info").add(l.display("target.name"))))
                            )
                            .bottom(extra.element(l))
            );
        }
    }

    @Test
    void flatAndNestedTreesProduceIdenticalReadDependenciesWithoutCreatingUi() {
        var info = metadata.resolve(Root.class);
        var flatShell = new FlatCard();
        var nestedShell = new NestedCard();

        var flatLayout = flatShell.describeLayout(info);
        var nestedLayout = nestedShell.describeLayout(info);

        assertThat(flatShell.getChildren()).isEmpty();
        assertThat(nestedShell.getChildren()).isEmpty();
        assertThat(FormReadDependencies.readPaths(Root.class, nestedLayout))
                .containsExactlyInAnyOrderElementsOf(FormReadDependencies.readPaths(Root.class, flatLayout))
                .containsExactlyInAnyOrder("target", "target.leaf");
    }

    @Test
    void layoutTreeVisitsDockAreasSplitPanesGroupsAndTabsInTopDownOrderWithContext() {
        var info = metadata.resolve(Root.class);
        var layout = new NestedCard().describeLayout(info);

        var visited = new ArrayList<String>();
        LayoutTree.walk(layout, (node, ctx) -> {
            if (node instanceof FieldNode field) {
                visited.add("field:" + field.fieldName()
                        + "|dock=" + ctx.dockArea()
                        + "|pane=" + ctx.splitPane()
                        + "|el=" + (ctx.enclosingElement() == null ? null : ctx.enclosingElement().id()));
            } else if (node instanceof DisplayNode display) {
                visited.add("display:" + display.key()
                        + "|tab=" + (ctx.enclosingTab() == null ? null : ctx.enclosingTab().id())
                        + "|pane=" + ctx.splitPane());
            } else if (node instanceof ExternalNode ext) {
                visited.add("external:" + ext.field().key() + "|dock=" + ctx.dockArea());
            }
        });

        assertThat(visited).containsExactly(
                "field:code|dock=null|pane=null|el=code",
                "field:target|dock=null|pane=null|el=target",
                "field:leaf|dock=null|pane=LEFT|el=leaf",
                "display:target.name|tab=info|pane=null",
                "external:extra|dock=BOTTOM"
        );
    }

    @Test
    void layoutTreeVisitsBothPanesOfVerticalSplitWithTopAndBottomRoles() {
        var split = new SplitNode("s", "Title", GroupOrientation.VERTICAL, 55, null,
                List.of(new FieldNode("code")),
                List.of(new FieldNode("target")));

        var seen = new ArrayList<String>();
        LayoutTree.walk(List.of(split), (node, ctx) -> {
            if (node instanceof FieldNode field) {
                seen.add(field.fieldName() + ":" + ctx.splitPane());
            }
        });

        assertThat(seen).containsExactly("code:TOP", "target:BOTTOM");
    }
}
