package org.ipro.query.ui.listform;

import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import org.ipro.metadata.GridViewState;
import org.ipro.query.list.QueryListDeclaration;
import org.ipro.query.list.QueryListDefinition;
import org.ipro.query.list.QueryListRegistry;
import org.ipro.query.model.QueryParameter;
import org.ipro.query.model.QueryParameterKind;
import org.ipro.query.model.QueryValueSource;
import org.ipro.query.ui.grid.*;
import org.springframework.security.access.AccessDeniedException;

import java.util.*;
import java.util.function.Function;

/** Declared query lists for forms and arbitrary screens. Construction does not read data. */
public final class QueryLists {
    private record Declaration(QueryListDefinition definition, Map<String, GridViewState> variants) { }
    private final Map<String, Declaration> declarations;
    private final QueryListRegistry registry;
    private final QueryGridEnvironment environment;
    private final QueryListViews views;
    private final QueryReferenceOpener references;
    private final Function<QueryListRegistry.Entry, QueryListCommands> commands;

    public QueryLists(List<QueryListDeclaration> declared, QueryListRegistry registry, QueryGridEnvironment environment,
                      QueryListViews views, QueryReferenceOpener references,
                      Function<QueryListRegistry.Entry, QueryListCommands> commands) {
        var all = new LinkedHashMap<String, Declaration>();
        for (var source : declared) {
            var definition = source.definition();
            if (definition.provenance() != org.ipro.filtergrid.projection.QueryProvenance.DECLARED)
                throw new IllegalArgumentException("Query list must be declared in code: " + definition.key());
            var variants = Map.copyOf(source.variants());
            variants.forEach((name, layout) -> {
                if (!name.matches("[a-z0-9][a-z0-9-]*") || layout.fixedFilter() != null)
                    throw new IllegalArgumentException("Invalid query list variant: " + name);
            });
            if (all.putIfAbsent(definition.key(), new Declaration(definition, variants)) != null)
                throw new IllegalArgumentException("Duplicate query list: " + definition.key());
        }
        declarations = Map.copyOf(all);
        this.registry = Objects.requireNonNull(registry);
        this.environment = Objects.requireNonNull(environment);
        this.views = views;
        this.references = references;
        this.commands = commands;
    }

    /** Metadata only: safe for startup validation, including without a current user or UI. */
    public QueryListDefinition definition(String key) { return declaration(key).definition(); }
    public GridViewState layout(String key, String variant) {
        var declared = declaration(key);
        if (variant == null) return declared.definition().standardView();
        var result = declared.variants().get(variant);
        if (result == null) throw new IllegalArgumentException("Unknown query list variant: " + key + ":" + variant);
        return result;
    }
    public Map<String, QueryParameter> parameters(String key) {
        var result = new LinkedHashMap<String, QueryParameter>();
        for (var parameter : definition(key).query().parameters()) {
            if (parameter.valueSource() != QueryValueSource.FORM) continue;
            if (parameter.kind() == QueryParameterKind.RANGE) {
                result.put(parameter.fromBinding(), parameter); result.put(parameter.toBinding(), parameter);
            } else result.put(parameter.name(), parameter);
        }
        return Collections.unmodifiableMap(result);
    }
    public Set<String> requiredParameters(String key) {
        var required = new LinkedHashSet<String>();
        parameters(key).forEach((name, parameter) -> { if (parameter.required()) required.add(name); });
        return Set.copyOf(required);
    }
    public boolean canRead(String key) {
        declaration(key);
        return registry.findOpenable(key).filter(QueryListRegistry.Entry::declared).isPresent();
    }
    public Instance create(String key) { declaration(key); return new Instance(key); }

    private Declaration declaration(String key) {
        var result = declarations.get(key);
        if (result == null) throw new IllegalArgumentException("Query list is not declared in code: " + key);
        return result;
    }
    private QueryListRegistry.Entry requireOpen(String key) {
        return registry.findOpenable(key).filter(QueryListRegistry.Entry::declared)
                .filter(entry -> entry.definition().equals(definition(key))).orElseThrow(
                        () -> new AccessDeniedException("Список по запросу недоступен: " + key));
    }

    /** Configure a fresh instance before attaching it. Parameter changes rerun using the same form. */
    public final class Instance extends VerticalLayout {
        private final String key;
        private final Map<String, Object> values = new LinkedHashMap<>();
        private String variant;
        private boolean embedded, gridOnly, readOnly;
        private ProjectionListForm form;
        private Instance(String key) { this.key = key; setPadding(false); setSpacing(false); setSizeFull(); }
        public Instance setVariant(String variant) {
            if (form != null) throw new IllegalStateException("Choose the variant before opening the query list");
            layout(key, variant); this.variant = variant; return this;
        }
        public Instance embedded() {
            if (form != null) throw new IllegalStateException("Configure embedding before opening");
            embedded = true; return this;
        }
        public Instance gridOnly() {
            if (form != null) throw new IllegalStateException("Configure gridOnly before opening");
            embedded = true; gridOnly = true; return this;
        }
        public Instance setParameter(String name, Object value) {
            var next = new LinkedHashMap<>(values); next.put(name, value); return setParameters(next);
        }
        public Instance setParameters(Map<String, Object> bindings) {
            var names = parameters(key).keySet();
            if (!names.containsAll(bindings.keySet())) throw new IllegalArgumentException("Unknown or non-form query parameter");
            if (values.equals(bindings)) return this;
            values.clear(); values.putAll(bindings);
            if (form != null) {
                form.panel().setBoundValues(values);
                if (isAttached()) form.panel().run();
            }
            return this;
        }
        public void setReadOnly(boolean value) { readOnly = value; if (form != null) form.setReadOnly(value); }
        public ProjectionListForm form() {
            if (form == null) {
                var entry = requireOpen(key);
                var definition = entry.definition();
                var spec = QueryGridSpec.of(definition.title(), entry.launchKey(), definition.query())
                        .withMode(definition.mode()).withStandardState(QueryGridState.fromViewState(layout(key, variant)))
                        .withCommandColumn(definition.commandObject() == null ? null : definition.commandObject().column());
                var guarded = new QueryGridEnvironment(environment.projections().withReadAccess(() -> requireOpen(key)),
                        environment.labels(), environment.selection(), environment.tasks(), environment.history(), environment.user());
                var options = new QueryListOptions(variant, embedded, views, null, gridOnly);
                form = new ProjectionListForm(guarded, spec, key, options);
                form.panel().setBoundValues(values);
                form.panel().setReferenceOpener(references);
                if (commands != null) form.configureCommands(definition.commands(), commands.apply(entry));
                form.setReadOnly(readOnly);
                addAndExpand(form);
            }
            return form;
        }
        @Override protected void onAttach(AttachEvent event) { super.onAttach(event); form(); }
    }
}
