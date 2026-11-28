package org.ip.views.utr;

import com.vaadin.flow.server.VaadinSession;
import org.ipro.query.model.QueryDefinition;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Bounded, one-use handoff. Query text is never put in a URL or an application-wide cache. */
public final class UtrDraftHandoff {
    private static final String ATTRIBUTE = UtrDraftHandoff.class.getName();
    private UtrDraftHandoff() { }

    public static String put(QueryDefinition query) {
        var session = VaadinSession.getCurrent();
        if (session == null) throw new IllegalStateException("Сеанс недоступен");
        synchronized (session) {
            var drafts = drafts(session);
            while (drafts.size() >= 8) drafts.remove(drafts.keySet().iterator().next());
            String token = UUID.randomUUID().toString();
            drafts.put(token, query);
            return token;
        }
    }

    public static QueryDefinition take(String token) {
        var session = VaadinSession.getCurrent();
        if (session == null || token == null || !token.matches("[0-9a-f-]{36}")) return null;
        synchronized (session) { return drafts(session).remove(token); }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, QueryDefinition> drafts(VaadinSession session) {
        var drafts = (Map<String, QueryDefinition>) session.getAttribute(ATTRIBUTE);
        if (drafts == null) { drafts = new LinkedHashMap<>(); session.setAttribute(ATTRIBUTE, drafts); }
        return drafts;
    }
}
