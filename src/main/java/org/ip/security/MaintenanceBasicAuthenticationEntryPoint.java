package org.ip.security;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.www.BasicAuthenticationEntryPoint;

/** Returns a maintenance response after valid credentials, retaining standard Basic failures. */
public final class MaintenanceBasicAuthenticationEntryPoint implements AuthenticationEntryPoint {
    private final BasicAuthenticationEntryPoint delegate = new BasicAuthenticationEntryPoint();
    private final ObjectMapper json = new ObjectMapper();

    public MaintenanceBasicAuthenticationEntryPoint() {
        this("Realm");
    }

    public MaintenanceBasicAuthenticationEntryPoint(String realmName) {
        delegate.setRealmName(realmName);
        delegate.afterPropertiesSet();
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException exception) throws IOException, ServletException {
        if (exception instanceof MaintenanceLoginBlockedException blocked) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setHeader("Cache-Control", "no-store");
            var body = blocked.isPolicyUnavailable()
                    ? Map.of("error", MaintenanceLoginBlockedException.UNAVAILABLE_MESSAGE,
                             "code", "MAINTENANCE_UNAVAILABLE")
                    : Map.of("error", "Вход временно закрыт на обслуживание.",
                             "code", "MAINTENANCE_LOGIN_BLOCKED", "reason", blocked.reason());
            response.getWriter().write(json.writeValueAsString(body));
            return;
        }
        delegate.commence(request, response, exception);
    }
}
