package org.ip.security;

import org.ipro.telemetry.api.SessionKeys;
import org.springframework.context.ApplicationListener;
import org.springframework.security.authentication.event.InteractiveAuthenticationSuccessEvent;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
final class InteractiveLoginSessionKeyListener
        implements ApplicationListener<InteractiveAuthenticationSuccessEvent> {

    @Override
    public boolean supportsAsyncExecution() {
        return false;
    }

    @Override
    public void onApplicationEvent(InteractiveAuthenticationSuccessEvent event) {
        if (event.getGeneratedBy() != UsernamePasswordAuthenticationFilter.class
                || !event.getAuthentication().isAuthenticated()
                || SecurityContextHolder.getContext().getAuthentication() != event.getAuthentication()
                || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return;
        }
        var request = attributes.getRequest();
        if (!"POST".equals(request.getMethod())
                || !request.getRequestURI().equals(request.getContextPath() + "/login")) {
            return;
        }
        var session = request.getSession(false);
        if (session != null) {
            try {
                SessionKeys.startInteractiveLogin(session::setAttribute);
            } catch (IllegalStateException ignored) {
                // Другой запрос мог инвалидировать сеанс до записи ключа.
            }
        }
    }
}
