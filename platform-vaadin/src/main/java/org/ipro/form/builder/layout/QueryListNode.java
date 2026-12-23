package org.ipro.form.builder.layout;

import org.ipro.metadata.ColumnPath;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** A declared query list addressed by key. No query text or persistence types in the form API. */
public record QueryListNode(String key, String variant, Map<String, SelectionValue> parameters,
                            boolean gridOnly) implements LayoutNode {
    public QueryListNode(String key, String variant, Map<String, SelectionValue> parameters) {
        this(key, variant, parameters, false);
    }

    public QueryListNode {
        if (key == null || !key.matches("[a-z0-9]+(?:[.-][a-z0-9]+)*")) throw new IllegalArgumentException("Invalid query list key: " + key);
        if (variant != null && !variant.matches("[a-z0-9][a-z0-9-]*")) throw new IllegalArgumentException("Invalid query list variant: " + variant);
        var copy = new LinkedHashMap<String, SelectionValue>();
        parameters.forEach((name, value) -> {
            if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Invalid query parameter: " + name);
            copy.put(name, Objects.requireNonNull(value));
        });
        parameters = Collections.unmodifiableMap(copy);
    }

    public Map<String, Class<?>> sourceTypes(Class<?> parentType) {
        var types = new LinkedHashMap<String, Class<?>>();
        parameters.forEach((name, value) -> types.put(name, switch (value) {
            case SelectionValue.Self self -> parentType;
            case SelectionValue.FieldValue field -> ColumnPath.resolve(parentType, field.path()).getJavaType();
            case SelectionValue.Constant constant -> constant.value() == null ? null : constant.value().getClass();
        }));
        return Collections.unmodifiableMap(types);
    }
}
