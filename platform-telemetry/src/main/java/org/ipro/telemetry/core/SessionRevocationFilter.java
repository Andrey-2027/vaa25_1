package org.ipro.telemetry.core;

import java.io.IOException;
import java.util.Objects;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

/** After Spring Security authentication, before servlet/UI locks. No SQL or physical session close. */
public final class SessionRevocationFilter extends OncePerRequestFilter {
    private final LocalPresenceRegistry presence;
    public SessionRevocationFilter(LocalPresenceRegistry presence) { this.presence = Objects.requireNonNull(presence); }
    /** Capture cookie identity before Security can load it and a concurrent close can remove the session. */
    public static jakarta.servlet.Filter identityCapture() {
        return new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                HttpSessionKeys.capture(request); chain.doFilter(request, response);
            }
        };
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var key = HttpSessionKeys.authenticatedSessionKey(request);
        var admission = key == null ? null : presence.enterRequest(key);
        if (key != null && admission == null) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Interactive session has been revoked");
            return;
        }
        try { chain.doFilter(request, response); }
        finally {
            if (admission != null) {
                if (request.isAsyncStarted()) {
                    var listener = new jakarta.servlet.AsyncListener() {
                        @Override public void onComplete(jakarta.servlet.AsyncEvent event) { admission.close(); }
                        @Override public void onTimeout(jakarta.servlet.AsyncEvent event) { }
                        @Override public void onError(jakarta.servlet.AsyncEvent event) { }
                        @Override public void onStartAsync(jakarta.servlet.AsyncEvent event) { event.getAsyncContext().addListener(this); }
                    };
                    try { request.getAsyncContext().addListener(listener); }
                    catch (IllegalStateException alreadyCompleted) { admission.close(); }
                } else admission.close();
            }
        }
    }
}
