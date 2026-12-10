package org.ipro.data;

import org.hibernate.Hibernate;
import org.hibernate.proxy.HibernateProxy;
import org.ipro.identity.IdentifiableEntity;

/** Read already-known persistence identity without initializing proxies or issuing queries. */
public final class PersistentIdentity {
    private PersistentIdentity() { }

    public static boolean isPropertyLoaded(Object entity, String property) {
        return entity != null && Hibernate.isPropertyInitialized(entity, property);
    }

    /** Null denotes a new entity; unsupported identity types are rejected, never guessed. */
    public static Long longId(Object entity) {
        if (entity == null) return null;
        Object id;
        if (entity instanceof HibernateProxy proxy) {
            // getIdentifier() may initialize under JPA proxy compliance.
            id = proxy.getHibernateLazyInitializer().getInternalIdentifier();
        } else if (entity instanceof IdentifiableEntity<?> identifiable) {
            id = identifiable.getId();
        } else {
            throw new IllegalStateException("Entity is not identifiable");
        }
        if (id == null || id instanceof Long) return (Long) id;
        throw new IllegalStateException("Unsupported identity type");
    }
}
