package org.ipro.form.registry;

import com.vaadin.flow.component.Component;
import java.util.Map;

/** Runtime handle shared by entity and query lists; it never participates in parent saving. */
public interface EmbeddedListContent {
    Component component();
    void setBindings(Map<String, Object> bindings);
    void setReadOnly(boolean readOnly);
}
