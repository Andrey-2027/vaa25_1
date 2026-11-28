package org.ipro.rest.web.rls;

import org.ipro.rls.RlsReadableIdsCache;
import org.ipro.rls.RlsReadableIdsResolver;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Objects;

/**
 * HTTP-context-aware readable-ids source (F-REST-READ-4 §4.2).
 *
 * <p>A request marked by {@link RestRequestContext} is served by the request-scoped
 * {@link RestReadableIdsCache}; UI requests use the session-scoped {@link RlsReadableIdsCache}.
 * Background work without HTTP attributes reads current grants directly through AccessService.
 * The session cache is dereferenced lazily and only on the UI path. Because the
 * web auto-configuration runs before {@code RlsAutoConfiguration}, this bean replaces the
 * delegating default resolver, and two independent resolver beans stop startup at the activator
 * instead of being chosen silently.</p>
 */
public class RestAwareRlsReadableIdsResolver implements RlsReadableIdsResolver {

    private final ObjectProvider<RestReadableIdsCache> requestCacheProvider;
    private final ObjectProvider<RlsReadableIdsCache> sessionCacheProvider;
    private final org.ipro.rls.AccessService backgroundAccess;

    public RestAwareRlsReadableIdsResolver(ObjectProvider<RestReadableIdsCache> requestCacheProvider,
                                           ObjectProvider<RlsReadableIdsCache> sessionCacheProvider) {
        this(requestCacheProvider, sessionCacheProvider, null);
    }

    public RestAwareRlsReadableIdsResolver(ObjectProvider<RestReadableIdsCache> requestCacheProvider,
            ObjectProvider<RlsReadableIdsCache> sessionCacheProvider, org.ipro.rls.AccessService backgroundAccess) {
        this.requestCacheProvider = Objects.requireNonNull(requestCacheProvider,
            "requestCacheProvider must not be null");
        this.sessionCacheProvider = Objects.requireNonNull(sessionCacheProvider,
            "sessionCacheProvider must not be null");
        this.backgroundAccess = backgroundAccess;
    }

    @Override
    public List<Long> getReadableIds(String dimension, String username) {
        if (RestRequestContext.isActive()) {
            return requestCacheProvider.getObject().getReadableIds(dimension, username);
        }
        if (backgroundAccess != null
                && org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() == null) {
            return backgroundAccess.getReadableIds(dimension, username);
        }
        RlsReadableIdsCache sessionCache = sessionCacheProvider.getIfAvailable();
        if (sessionCache == null) {
            throw new IllegalStateException("REST read resolver is active outside the REST request "
                + "namespace, but no session-scoped RlsReadableIdsCache is available: a UI-path "
                + "read cannot resolve readable ids");
        }
        return sessionCache.getReadableIds(dimension, username);
    }
}
