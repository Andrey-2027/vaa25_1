package org.ip.views.query;

import com.vaadin.flow.component.Component;
import org.ipro.form.builder.layout.QueryListNode;
import org.ipro.form.builder.layout.SelectionValue;
import org.ipro.form.registry.EmbeddedListContent;
import org.ipro.form.registry.EmbeddedQueryListFactory;
import org.ipro.query.model.QueryParameter;
import org.ipro.query.model.QueryParameterKind;
import org.ipro.query.ui.listform.QueryLists;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/** The form/query boundary lives in the application, not in either reusable UI module. */
@Service
public class ApplicationEmbeddedQueryLists implements EmbeddedQueryListFactory {
    private final QueryLists lists;
    private final QueryWorkbenchAccess access;
    public ApplicationEmbeddedQueryLists(QueryLists lists, QueryWorkbenchAccess access) {
        this.lists = lists; this.access = access;
    }

    @Override public void validate(QueryListNode definition, Class<?> parentType) {
        lists.layout(definition.key(), definition.variant());
        var parameters = lists.parameters(definition.key());
        var types = definition.sourceTypes(parentType);
        parameters.forEach((name, parameter) -> {
            if (parameter.required() && parameter.defaultValue() == null && !types.containsKey(name))
                throw new IllegalArgumentException("Required query parameter is not bound: " + name);
        });
        types.forEach((name, actual) -> {
            var parameter = parameters.get(name);
            if (parameter == null) throw new IllegalArgumentException("Unknown or non-form query parameter: " + name);
            if (actual == null) {
                if (parameter.required()) throw new IllegalArgumentException("Required parameter cannot be null: " + name);
                return;
            }
            requireCompatible(expectedType(parameter), actual, name);
            if (parameter.kind() == QueryParameterKind.ENTITY_LIST
                    && definition.parameters().get(name) instanceof SelectionValue.Constant constant
                    && constant.value() instanceof Collection<?> items) {
                var entityType = entityType(parameter);
                for (var value : items) {
                    if (value == null) throw new IllegalArgumentException("Null entity list item: " + name);
                    requireCompatible(entityType, value.getClass(), name);
                }
            }
        });
    }

    private static Class<?> expectedType(QueryParameter parameter) {
        if (parameter.kind() == QueryParameterKind.ENTITY) return entityType(parameter);
        if (parameter.kind() == QueryParameterKind.ENTITY_LIST) return Collection.class;
        return switch (parameter.scalarType()) {
            case TEXT -> String.class;
            case INTEGER, DECIMAL -> Number.class;
            case DATE -> java.time.LocalDate.class;
            case DATETIME -> java.time.LocalDateTime.class;
            case BOOLEAN -> Boolean.class;
            case ENUM -> Enum.class;
            case UNRESOLVED -> Object.class;
        };
    }
    private static Class<?> entityType(QueryParameter parameter) {
        try { return Class.forName(java.util.Objects.requireNonNull(parameter.entityClass(), "Entity parameter type")); }
        catch (ClassNotFoundException unknown) { throw new IllegalArgumentException("Unknown parameter entity", unknown); }
    }
    private static void requireCompatible(Class<?> expected, Class<?> actual, String name) {
        actual = org.springframework.util.ClassUtils.resolvePrimitiveIfNecessary(actual);
        if (!expected.isAssignableFrom(actual))
            throw new IllegalArgumentException("Query parameter '" + name + "' expects " + expected.getName() + ", got " + actual.getName());
    }
    @Override public boolean canRead(String key) { return access.allows() && lists.canRead(key); }
    @Override public Set<String> requiredParameters(String key) { return lists.requiredParameters(key); }
    @Override public EmbeddedListContent create(QueryListNode definition, Map<String, Object> parameters) {
        if (!canRead(definition.key())) throw new org.springframework.security.access.AccessDeniedException("Список недоступен");
        var instance = lists.create(definition.key()).setVariant(definition.variant()).embedded();
        if (definition.gridOnly()) instance.gridOnly();
        instance.setParameters(parameters);
        instance.form();
        return new EmbeddedListContent() {
            @Override public Component component() { return instance; }
            @Override public void setBindings(Map<String, Object> next) { instance.setParameters(next); }
            @Override public void setReadOnly(boolean value) { instance.setReadOnly(value); }
        };
    }
}
