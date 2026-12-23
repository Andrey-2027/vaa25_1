package org.ipro.form.builtin;

import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import org.ipro.form.builder.layout.EmbeddedListNode;
import org.ipro.form.builder.layout.SelectionValue;
import org.ipro.form.registry.EmbeddedListFactory;
import org.ipro.form.registry.EmbeddedListContent;
import org.ipro.form.registry.EmbeddedQueryListFactory;
import org.ipro.form.builder.layout.QueryListNode;
import org.ipro.identity.IdentifiableEntity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/** Per-opening runtime state. Does not bind to or save the parent aggregate. */
final class EmbeddedListHost extends Div {
    private final Supplier<Boolean> canRead;
    private final Function<Map<String, Object>, EmbeddedListContent> create;
    private final Function<String, String> caption;
    private final java.util.Set<String> required;
    private final Function<String, Object> values;
    private final Map<String, SelectionValue> filters;
    private final boolean declaredVisible;
    private final boolean readOnly;
    private boolean retainOnParentChange;
    private boolean contextReadOnly;
    private IdentifiableEntity<Long> parent;
    private Long parentId;
    private EmbeddedListContent list;
    private Map<String, Object> appliedFilters = Map.of();
    private Runnable visibilityChanged = () -> { };

    EmbeddedListHost(EmbeddedListNode definition, Class<?> parentType, Supplier<EmbeddedListFactory> factory,
                     Function<String, Object> values, boolean declaredVisible, boolean readOnly) {
        this(definition.filtersFor(parentType), values, declaredVisible, readOnly,
                () -> factory.get().canRead(definition.entityClass()), bindings -> {
                    var created = factory.get().create(definition, bindings);
                    created.configureCommandLayout(definition.commands());
                if (definition.gridOnly()) created.setGridOnly(true);
                    boolean initiallyReadOnly = created.isReadOnly();
                    return new EmbeddedListContent() {
                        @Override public com.vaadin.flow.component.Component component() { return created; }
                        @Override public void setBindings(Map<String, Object> next) {
                            created.getGrid().deselectAll();
                            created.setOpeningContextFilters(next);
                        }
                        @Override public void setReadOnly(boolean value) { created.setReadOnly(value || initiallyReadOnly); }
                    };
                }, definition.filtersFor(parentType).keySet(),
                name -> org.ipro.metadata.ColumnPath.resolve(definition.entityClass(), name).getLabel());
    }

    EmbeddedListHost(QueryListNode definition, Class<?> parentType, Supplier<EmbeddedQueryListFactory> factory,
                     Function<String, Object> values, boolean declaredVisible, boolean readOnly) {
        this(definition.parameters(), values, declaredVisible, readOnly,
                () -> factory.get().canRead(definition.key()), bindings -> factory.get().create(definition, bindings),
                factory.get().requiredParameters(definition.key()), Function.identity());
        factory.get().validate(definition, parentType);
    }

    private EmbeddedListHost(Map<String, SelectionValue> filters, Function<String, Object> values,
            boolean declaredVisible, boolean readOnly, Supplier<Boolean> canRead,
            Function<Map<String, Object>, EmbeddedListContent> create, java.util.Set<String> required,
            Function<String, String> caption) {
        this.canRead = canRead;
        this.create = create;
        this.required = java.util.Set.copyOf(required);
        this.caption = caption;
        this.values = values;
        this.filters = filters;
        this.declaredVisible = declaredVisible;
        this.readOnly = readOnly;
        setWidthFull();
        updateAccess();
        if (isVisible()) showMessage("Запишите объект, чтобы увидеть список.");
    }

    void onVisibilityChanged(Runnable listener) { visibilityChanged = Objects.requireNonNull(listener); }
    void retainOnParentChange() { retainOnParentChange = true; }
    void setContextReadOnly(boolean value) {
        contextReadOnly = value;
        if (list != null) list.setReadOnly(readOnly || contextReadOnly);
    }

    void parentChanged(IdentifiableEntity<Long> value) {
        Long id = value == null ? null : value.getId();
        if ((!retainOnParentChange && !Objects.equals(parentId, id)) || id == null) discard();
        parent = value;
        parentId = id;
        refreshAccess();
    }

    void refreshAccess() {
        if (updateAccess() && parentId == null) showMessage("Запишите объект, чтобы увидеть список.");
    }

    void activate() {
        if (!updateAccess() || parentId == null) return;
        var opening = openingFilters();
        if (opening == null) return;
        if (list == null) {
            var created = Objects.requireNonNull(create.apply(snapshot(opening)), "Embedded list factory returned null");
            var component = Objects.requireNonNull(created.component());
            if (component.getParent().isPresent()) throw new IllegalStateException("Embedded list factory reused an attached list");
            if (com.vaadin.flow.component.ComponentUtil.getData(component, EmbeddedListHost.class) != null)
                throw new IllegalStateException("Embedded list factory reused a list from another opening");
            com.vaadin.flow.component.ComponentUtil.setData(component, EmbeddedListHost.class, this);
            created.setReadOnly(readOnly || contextReadOnly);
            removeAll();
            list = created;
            appliedFilters = snapshot(opening);
            add(component);
        } else applyFilters(opening);
    }

    boolean usesSource(String field) {
        return filters.values().stream().anyMatch(value -> value instanceof SelectionValue.FieldValue source
            && source.path().split("\\.",2)[0].equals(field));
    }

    /** Update cached lists too, but never construct a list on a hidden tab. */
    void contextChanged() {
        if (list == null || parentId == null || !updateAccess()) return;
        var opening = openingFilters();
        if (opening != null) applyFilters(opening);
    }

    private void applyFilters(Map<String,Object> opening) {
        if (!appliedFilters.equals(opening)) {
            list.setBindings(opening);
            appliedFilters = snapshot(opening);
        }
    }

    private Map<String,Object> openingFilters() {
        var opening = new LinkedHashMap<String, Object>();
        for (var entry : filters.entrySet()) {
            Object value = switch (entry.getValue()) {
                case SelectionValue.Self self -> parent;
                case SelectionValue.Constant constant -> constant.value();
                case SelectionValue.FieldValue field -> values.apply(field.path());
            };
            if (required.contains(entry.getKey()) && (value == null || value instanceof String text && text.isBlank())) {
                discard();
                showMessage("Сначала заполните значение для отбора: "
                    + caption.apply(entry.getKey()));
                return null;
            }
            opening.put(entry.getKey(), value);
        }
        return opening;
    }

    private boolean updateAccess() {
        boolean allowed = declaredVisible && canRead.get();
        boolean changed = isVisible() != allowed;
        setVisible(allowed);
        if (!allowed) discard();
        if (changed) visibilityChanged.run();
        return allowed;
    }

    private void discard() { removeAll(); list = null; appliedFilters = Map.of(); }
    private static Map<String, Object> snapshot(Map<String, Object> values) {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
    private void showMessage(String text) { removeAll(); add(new Span(text)); }
}
