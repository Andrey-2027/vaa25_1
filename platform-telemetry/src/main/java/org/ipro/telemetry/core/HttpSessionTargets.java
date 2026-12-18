package org.ipro.telemetry.core;

import jakarta.servlet.http.HttpSession;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.ipro.telemetry.api.SessionTerminationService.Target;

/** Process-local servlet handles; never persisted or carried across JVMs. */
public final class HttpSessionTargets {
    private final ConcurrentHashMap<UUID, Binding> bindings = new ConcurrentHashMap<>();

    void register(UUID key, String user, HttpSession session) {
        bindings.compute(key, (id, previous) -> previous == null ? new Binding(user, session) : previous);
    }

    /** False while a physical attempt still has to observe Vaadin destruction. */
    boolean unregister(UUID key) {
        Binding binding = bindings.get(key);
        if (binding == null) return true;
        synchronized (binding) {
            if (binding.closing) return false;
            bindings.remove(key, binding);
            return true;
        }
    }

    public Binding find(Target target) {
        Binding binding = bindings.get(target.sessionKey());
        return binding != null && target.userId().equals(binding.user) ? binding : null;
    }

    public void completed(Target target, Binding binding) { bindings.remove(target.sessionKey(), binding); }

    public static final class Binding {
        private final String user;
        private final HttpSession session;
        private boolean closing;

        private Binding(String user, HttpSession session) { this.user = user; this.session = session; }
        public HttpSession session() { return session; }
        /** Attribute removal during invalidate must not publish ENDED before Vaadin destruction. */
        public synchronized void beginClosing() { closing = true; }
    }
}
