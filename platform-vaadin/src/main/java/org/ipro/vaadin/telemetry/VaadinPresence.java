package org.ipro.vaadin.telemetry;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.component.UI;
import java.io.Serializable;
import java.util.UUID;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.builtin.ListForm;
import org.ipro.form.coordinator.ItemFormWrapperView;
import org.ipro.form.coordinator.ListFormWrapper;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.core.LocalPresenceRegistry;

/** Hooks for declared form changes and explicitly observed user actions. */
public final class VaadinPresence implements Serializable {
    private static final long serialVersionUID = 1L;
    private final UUID sessionKey;
    private final UUID tabId = UUID.randomUUID();
    private final transient LocalPresenceRegistry registry;

    private VaadinPresence(LocalPresenceRegistry registry, UUID sessionKey) {
        this.registry = registry;
        this.sessionKey = sessionKey;
    }

    static void attach(UI ui, LocalPresenceRegistry registry) {
        UUID key = SessionKeys.current();
        if (key == null || ComponentUtil.getData(ui, VaadinPresence.class) != null) return;
        var tab = new VaadinPresence(registry, key);
        if (!registry.openTab(key, tab.tabId)) return;
        ComponentUtil.setData(ui, VaadinPresence.class, tab);
        ui.addHeartbeatListener(event -> tab.reply());
        ui.addPollListener(event -> {
            if (event.isFromClient()) tab.reply();
        });
        ui.addDetachListener(event -> tab.close());
    }

    public static void formChanged(Component owner, Component form) {
        var tab = tabOf(owner);
        if (tab != null && tab.registry != null) {
            tab.registry.formChanged(tab.sessionKey, tab.tabId, formLabel(form));
        }
    }

    /** Call from an explicit client event for a supported action. */
    public static void observedAction(Component source) {
        var tab = tabOf(source);
        if (tab != null && tab.registry != null && tab.sessionKey.equals(SessionKeys.current())) {
            tab.registry.observedAction(tab.sessionKey, tab.tabId);
        }
    }

    private static VaadinPresence tabOf(Component source) {
        var ui = source.getUI().orElse(null);
        return ui == null ? null : ComponentUtil.getData(ui, VaadinPresence.class);
    }

    private static String formLabel(Component form) {
        if (form == null) return null;
        var declaredForm = switch (form) {
            case ItemFormWrapperView wrapper -> wrapper.getItemForm();
            case ListFormWrapper wrapper -> wrapper.getListForm();
            default -> form;
        };
        if (declaredForm instanceof ItemForm<?> item && item.getEntityClass() != null) {
            return "item:" + item.getEntityClass().getSimpleName();
        }
        if (declaredForm instanceof ListForm<?, ?> list && list.getMetadata() != null) {
            return "list:" + list.getMetadata().getEntityClass().getSimpleName();
        }
        return form.getClass().getSimpleName();
    }

    private void reply() {
        if (registry != null) registry.browserReply(sessionKey, tabId);
    }

    private void close() {
        if (registry != null) registry.closeTab(sessionKey, tabId);
    }
}
