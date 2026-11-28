package org.ip.views.query;

import org.ip.model.Workshop;
import org.ipro.filtergrid.projection.QueryProvenance;
import org.ipro.form.builder.layout.QueryListNode;
import org.ipro.form.builder.layout.SelectionValue;
import org.ipro.query.list.*;
import org.ipro.query.model.*;
import org.ipro.query.ui.grid.QueryGridEnvironment;
import org.ipro.query.ui.listform.QueryLists;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmbeddedQueryListValidationTest {
    private final QueryListRegistry registry = mock(QueryListRegistry.class);
    private final QueryGridEnvironment grid = mock(QueryGridEnvironment.class);
    private final QueryWorkbenchAccess access = mock(QueryWorkbenchAccess.class);
    private final QueryParameter owner = QueryParameter.required("workshop").withKind(QueryParameterKind.ENTITY)
            .withEntityClass(Workshop.class.getName());
    private final QueryParameter number = new QueryParameter("amount", "amount", "Amount", QueryParameterKind.SCALAR,
            QueryScalarType.DECIMAL, null, QueryValueSource.FORM, false, true, null, QueryComputedValue.NONE, null, 1);
    private ApplicationEmbeddedQueryLists factory() {
        var definition = new QueryListDefinition("declared.rows", "Rows",
                new QueryDefinition("select 1", null, null, null, List.of(owner, number)), null, null, null,
                Set.of(), QueryProvenance.DECLARED);
        var lists = new QueryLists(List.of(() -> definition), registry, grid, null, null, null);
        return new ApplicationEmbeddedQueryLists(lists, access);
    }
    @Test void startupValidationUsesOnlyDeclarationsAndCompatibleSourceTypes() {
        factory().validate(new QueryListNode("declared.rows", null, Map.of("workshop", new SelectionValue.Self(),
                "amount", new SelectionValue.Constant(42))), Workshop.class);
        verifyNoInteractions(registry, grid, access);
    }
    @Test void rejectsStoredKeysMissingBindingsUnknownParametersAndIncompatibleTypes() {
        var factory = factory();
        assertThatThrownBy(() -> factory.validate(new QueryListNode("stored.rows", null, Map.of()), Workshop.class))
                .hasMessageContaining("not declared");
        assertThatThrownBy(() -> factory.validate(new QueryListNode("declared.rows", "unknown", Map.of()), Workshop.class))
                .hasMessageContaining("variant");
        assertThatThrownBy(() -> factory.validate(new QueryListNode("declared.rows", null, Map.of()), Workshop.class))
                .hasMessageContaining("not bound");
        assertThatThrownBy(() -> factory.validate(new QueryListNode("declared.rows", null,
                Map.of("workshop", new SelectionValue.FieldValue("name"))), Workshop.class)).hasMessageContaining("expects");
        assertThatThrownBy(() -> factory.validate(new QueryListNode("declared.rows", null,
                Map.of("workshop", new SelectionValue.Self(), "amount", new SelectionValue.Constant("text"))), Workshop.class))
                .hasMessageContaining("expects");
        verifyNoInteractions(registry, grid, access);
    }
    @Test void startupRejectsUnknownAndNullMandatorySourcesAndRuntimeFailsClosedWithoutLogin() {
        var factory = factory();
        assertThatThrownBy(() -> factory.validate(new QueryListNode("declared.rows", null,
                Map.of("workshop", new SelectionValue.Constant(null))), Workshop.class)).hasMessageContaining("null");
        assertThatThrownBy(() -> factory.validate(new QueryListNode("declared.rows", null,
                Map.of("workshop", new SelectionValue.Self(), "missing", new SelectionValue.Constant(1))), Workshop.class))
                .hasMessageContaining("Unknown");
        assertThat(factory.canRead("declared.rows")).isFalse();
        verifyNoInteractions(registry, grid);
    }
}
