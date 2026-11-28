package org.ipro.query.ui.listform;

import org.ipro.filtergrid.projection.*;
import org.ipro.metadata.GridViewState;
import org.ipro.query.list.*;
import org.ipro.query.model.*;
import org.ipro.query.ui.grid.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QueryListsTest {
    private final QueryListRegistry registry = mock(QueryListRegistry.class);
    private final List<Map<String, Object>> runs = new ArrayList<>();
    private final QueryListDefinition definition = new QueryListDefinition("test.rows", "Rows",
            new QueryDefinition("select x.id as id from Item x where :code is not null", null, null, null,
                    List.of(QueryParameter.required("code"), new QueryParameter("optional").withDefaultValue("\"fallback\""))),
            null, ProjectionExecutionMode.IN_MEMORY, null, Set.of(), QueryProvenance.DECLARED);
    private QueryLists lists() {
        var environment = new QueryGridEnvironment((spec, context, values) -> {
            runs.add(new LinkedHashMap<>(values));
            var projection = ProjectionDefinition.define("test").hql("select x.id as id from Item x where :code is not null and (:optional is null or x.name=:optional)")
                    .parameter("code", DataType.STRING, true).parameter("optional", DataType.STRING, false)
                    .column("id", "ID", DataType.LONG, true, true, true).rowKey("id").mode(spec.mode()).build();
            var strategy = new ExecutionStrategy() {
                public ProjectionDefinition definition() { return projection; }
                public long count(ExecutionContext context) { return 0; }
                public List<?> fetch(ExecutionContext context) { return List.of(); }
            };
            return new QueryProjectionSource.Prepared(projection, values, strategy, null, 30000);
        }, QueryReferenceLabels.identifiers(), null, QueryTaskRunner.direct(), new QueryRunHistory(), () -> "tester");
        var entry = new QueryListRegistry.Entry(definition.key(), definition.title(), definition, true, null, null, null, null, List.of());
        when(registry.findOpenable(definition.key())).thenReturn(Optional.of(entry));
        QueryListDeclaration source = new QueryListDeclaration() {
            public QueryListDefinition definition() { return definition; }
            public Map<String, GridViewState> variants() {
                var view = new GridViewState(List.of(), List.of());
                return Map.of("by-parent", view, "by-item", view);
            }
        };
        return new QueryLists(List.of(source), registry, environment, null, null, null);
    }
    @Test void metadataAndInstanceConfigurationNeverAskTheRegistryOrLoadRows() {
        var lists = lists();
        assertThat(lists.definition("test.rows")).isSameAs(definition);
        assertThat(lists.requiredParameters("test.rows")).containsExactly("code");
        lists.create("test.rows").setVariant("by-parent").setParameter("code", "A");
        verifyNoInteractions(registry); assertThat(runs).isEmpty();
        assertThatThrownBy(() -> lists.layout("test.rows", "unknown")).hasMessageContaining("variant");
        assertThatThrownBy(() -> lists.create("stored-only")).hasMessageContaining("not declared");
    }
    @Test void parentBindingsSatisfyMandatoryParametersAndExplicitNullOverridesTheDefault() {
        var instance = lists().create("test.rows").embedded().setVariant("by-parent")
                .setParameter("code", "A").setParameter("optional", null);
        var form = instance.form(); form.panel().run();
        assertThat(form.panel().phase()).as("%s", form.panel().failure()).isEqualTo(QueryGridPanel.Phase.READY);
        assertThat(runs).singleElement().satisfies(values -> assertThat(values)
                .containsEntry("code", "A").containsEntry("optional", null));
        form.panel().resetFilters(); form.panel().run();
        assertThat(runs.getLast()).containsEntry("code", "A");
        instance.setParameter("code", "B"); form.panel().run();
        assertThat(instance.form()).isSameAs(form);
        assertThat(runs.getLast()).containsEntry("code", "B");
    }
    @Test void variantsSeparateSavedViewsAndEachOpeningHasItsOwnComponent() {
        var lists = lists();
        var first = lists.create("test.rows").setVariant("by-parent").setParameter("code", "A");
        var second = lists.create("test.rows").setVariant("by-item").setParameter("code", "B");
        assertThat(first.form()).isNotSameAs(second.form());
        assertThat(first.form().formKey()).isEqualTo("querylist.test.rows:by-parent");
        assertThat(second.form().formKey()).isEqualTo("querylist.test.rows:by-item");
        assertThat(runs).isEmpty();
    }
    @Test void openingRefusesAccessBeforeConstructingTheGrid() {
        var lists = lists();
        when(registry.findOpenable("test.rows")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> lists.create("test.rows").form())
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThat(runs).isEmpty();
    }
}
