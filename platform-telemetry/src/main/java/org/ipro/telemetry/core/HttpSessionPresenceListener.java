package org.ipro.telemetry.core;

import java.util.UUID;

import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionBindingEvent;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.UserContext;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Mirrors the canonical interactive-login attribute and its servlet lifecycle. */
public final class HttpSessionPresenceListener implements HttpSessionAttributeListener {
    private final LocalPresenceRegistry registry;
    private final HttpSessionTargets targets;

    public HttpSessionPresenceListener(LocalPresenceRegistry registry) {
        this(registry, null);
    }
    public HttpSessionPresenceListener(LocalPresenceRegistry registry, HttpSessionTargets targets) { this.registry = registry; this.targets = targets; }

    @Override
    public void attributeAdded(HttpSessionBindingEvent event) {
        UUID key = eventKey(event);
        if (key != null) registerLogin(event, key);
    }

    @Override
    public void attributeReplaced(HttpSessionBindingEvent event) {
        UUID previous = eventKey(event);
        if (previous == null) return;
        UUID current = readKey(event);
        if (!previous.equals(current)) {
            logout(previous);
            if (current != null) registerLogin(event, current);
        }
    }

    @Override
    public void attributeRemoved(HttpSessionBindingEvent event) {
        UUID key = eventKey(event);
        if (key != null) logout(key);
    }

    private void logout(UUID key) { if (targets == null || targets.unregister(key)) registry.logout(key); }

    private void registerLogin(HttpSessionBindingEvent event, UUID expected) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && expected.equals(HttpSessionKeys.authenticatedSessionKey(attributes.getRequest()))) {
            String user = UserContext.defaultInstance().currentUsername();
            registry.login(expected, user, () -> expected.equals(readKey(event)));
            if (targets != null && registry.hasSession(expected, user)) targets.register(expected, user, event.getSession());
        }
    }

    private static UUID eventKey(HttpSessionBindingEvent event) {
        return SessionKeys.read(attribute -> attribute.equals(event.getName()) ? event.getValue() : null);
    }

    private static UUID readKey(HttpSessionBindingEvent event) {
        try {
            return SessionKeys.read(event.getSession()::getAttribute);
        } catch (IllegalStateException invalidated) {
            return null;
        }
    }
}
