package org.ipro.telemetry.core;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.ipro.telemetry.api.SessionKeys;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

final class HttpSessionKeys {
    private static final String CAPTURED = HttpSessionKeys.class.getName() + ".interactiveIdentity";
    private record Captured(UUID key, org.springframework.security.core.Authentication authentication) { }

    static void capture(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null) return;
        try {
            var saved = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            var key = SessionKeys.read(session::getAttribute);
            if (saved instanceof SecurityContext context && key != null)
                request.setAttribute(CAPTURED, new Captured(key, context.getAuthentication()));
        } catch (IllegalStateException invalidated) { }
    }

    private HttpSessionKeys() {
    }

    static UUID authenticatedSessionKey(HttpServletRequest request) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        var session = request.getSession(false);
        try {
            // Stateless authentication can arrive with a valid UI cookie for the same user.
            Object saved = session == null ? null : session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            if (saved instanceof SecurityContext context && context.getAuthentication() == authentication) {
                var key = SessionKeys.read(session::getAttribute);
                if (key != null) return key;
            }
        } catch (IllegalStateException invalidated) { }
        // Authentication can already have been loaded when physical invalidation removes HttpSession.
        // A separately authenticated Basic request has a different Authentication object and is unaffected.
        return request.getAttribute(CAPTURED) instanceof Captured captured && captured.authentication() == authentication ? captured.key() : null;
    }
}
