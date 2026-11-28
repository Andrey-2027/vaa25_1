package org.ipro.form.registry;

import org.ipro.form.builder.layout.QueryListNode;
import java.util.Map;
import java.util.Set;

/** Application bridge to query UI. Description validation must not execute queries or build UI. */
public interface EmbeddedQueryListFactory {
    void validate(QueryListNode definition, Class<?> parentType);
    boolean canRead(String key);
    Set<String> requiredParameters(String key);
    EmbeddedListContent create(QueryListNode definition, Map<String, Object> parameters);
}
