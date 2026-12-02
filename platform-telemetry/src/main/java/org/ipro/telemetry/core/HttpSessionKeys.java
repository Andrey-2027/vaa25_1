package org.ipro.telemetry.core;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.ipro.telemetry.api.SessionKeys;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

final class HttpSessionKeys {

    private HttpSessionKeys() {
    }

    static UUID authenticatedSessionKey(HttpServletRequest request) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        var session = request.getSession(false);
        if (session == null) {
            return null;
        }
        try {
            // Stateless authentication can arrive with a valid UI cookie for the same user.
            Object saved = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            return saved instanceof SecurityContext context && context.getAuthentication() == authentication
                    ? SessionKeys.read(session::getAttribute) : null;
        } catch (IllegalStateException invalidated) {
            return null;
        }
    }
}
