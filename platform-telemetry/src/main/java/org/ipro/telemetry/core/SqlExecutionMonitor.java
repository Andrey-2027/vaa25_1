package org.ipro.telemetry.core;

import org.hibernate.event.monitor.spi.DiagnosticEvent;
import org.hibernate.event.monitor.spi.EventMonitor;

/** Hibernate execution SQL, including reused prepared statements and batches; no statistics collector. */
public final class SqlExecutionMonitor implements EventMonitor {
    private final EventMonitor delegate;
    public SqlExecutionMonitor() {
        this(java.util.ServiceLoader.load(EventMonitor.class, SqlExecutionMonitor.class.getClassLoader()).stream()
                .filter(provider -> provider.type() != SqlExecutionMonitor.class).findFirst()
                .map(java.util.ServiceLoader.Provider::get).orElse(null));
    }
    SqlExecutionMonitor(EventMonitor delegate) { this.delegate = delegate; }
    private static DiagnosticEvent original(DiagnosticEvent event) {
        return event instanceof JdbcExecution.MonitorToken token ? token.delegate : event;
    }
    @Override public DiagnosticEvent beginJdbcPreparedStatementExecutionEvent() {
        return SqlTimingBridge.monitorStart(delegate == null ? null : delegate.beginJdbcPreparedStatementExecutionEvent(), false);
    }
    @Override public void completeJdbcPreparedStatementExecutionEvent(DiagnosticEvent event, String sql) {
        try { if (delegate != null) delegate.completeJdbcPreparedStatementExecutionEvent(original(event), sql); }
        finally { SqlTimingBridge.monitorEnd(event, sql); }
    }
    @Override public DiagnosticEvent beginJdbcBatchExecutionEvent() {
        return SqlTimingBridge.monitorStart(delegate == null ? null : delegate.beginJdbcBatchExecutionEvent(), true);
    }
    @Override public void completeJdbcBatchExecutionEvent(DiagnosticEvent event, String sql) {
        try { if (delegate != null) delegate.completeJdbcBatchExecutionEvent(original(event), sql); }
        finally { SqlTimingBridge.monitorEnd(event, sql); }
    }
    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginSessionOpenEvent() { return delegate == null ? null : delegate.beginSessionOpenEvent(); }

    @Override public void completeSessionOpenEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1) { if (delegate != null) delegate.completeSessionOpenEvent(p0, p1); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginSessionClosedEvent() { return delegate == null ? null : delegate.beginSessionClosedEvent(); }

    @Override public void completeSessionClosedEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1) { if (delegate != null) delegate.completeSessionClosedEvent(p0, p1); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginJdbcConnectionAcquisitionEvent() { return delegate == null ? null : delegate.beginJdbcConnectionAcquisitionEvent(); }

    @Override public void completeJdbcConnectionAcquisitionEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, java.lang.Object p2) { if (delegate != null) delegate.completeJdbcConnectionAcquisitionEvent(p0, p1, p2); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginJdbcConnectionReleaseEvent() { return delegate == null ? null : delegate.beginJdbcConnectionReleaseEvent(); }

    @Override public void completeJdbcConnectionReleaseEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, java.lang.Object p2) { if (delegate != null) delegate.completeJdbcConnectionReleaseEvent(p0, p1, p2); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginJdbcPreparedStatementCreationEvent() { return delegate == null ? null : delegate.beginJdbcPreparedStatementCreationEvent(); }

    @Override public void completeJdbcPreparedStatementCreationEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.String p1) { if (delegate != null) delegate.completeJdbcPreparedStatementCreationEvent(p0, p1); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginCachePutEvent() { return delegate == null ? null : delegate.beginCachePutEvent(); }

    @Override public void completeCachePutEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.Region p2, boolean p3, org.hibernate.event.monitor.spi.EventMonitor.CacheActionDescription p4) { if (delegate != null) delegate.completeCachePutEvent(p0, p1, p2, p3, p4); }

    @Override public void completeCachePutEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.access.CachedDomainDataAccess p2, org.hibernate.persister.entity.EntityPersister p3, boolean p4, org.hibernate.event.monitor.spi.EventMonitor.CacheActionDescription p5) { if (delegate != null) delegate.completeCachePutEvent(p0, p1, p2, p3, p4, p5); }

    @Override public void completeCachePutEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.access.CachedDomainDataAccess p2, org.hibernate.persister.entity.EntityPersister p3, boolean p4, boolean p5, org.hibernate.event.monitor.spi.EventMonitor.CacheActionDescription p6) { if (delegate != null) delegate.completeCachePutEvent(p0, p1, p2, p3, p4, p5, p6); }

    @Override public void completeCachePutEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.access.CachedDomainDataAccess p2, org.hibernate.persister.collection.CollectionPersister p3, boolean p4, org.hibernate.event.monitor.spi.EventMonitor.CacheActionDescription p5) { if (delegate != null) delegate.completeCachePutEvent(p0, p1, p2, p3, p4, p5); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginCacheGetEvent() { return delegate == null ? null : delegate.beginCacheGetEvent(); }

    @Override public void completeCacheGetEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.Region p2, boolean p3) { if (delegate != null) delegate.completeCacheGetEvent(p0, p1, p2, p3); }

    @Override public void completeCacheGetEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.Region p2, org.hibernate.persister.entity.EntityPersister p3, boolean p4, boolean p5) { if (delegate != null) delegate.completeCacheGetEvent(p0, p1, p2, p3, p4, p5); }

    @Override public void completeCacheGetEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.cache.spi.Region p2, org.hibernate.persister.collection.CollectionPersister p3, boolean p4) { if (delegate != null) delegate.completeCacheGetEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginFlushEvent() { return delegate == null ? null : delegate.beginFlushEvent(); }

    @Override public void completeFlushEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.event.spi.FlushEvent p1) { if (delegate != null) delegate.completeFlushEvent(p0, p1); }

    @Override public void completeFlushEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.event.spi.FlushEvent p1, boolean p2) { if (delegate != null) delegate.completeFlushEvent(p0, p1, p2); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginPartialFlushEvent() { return delegate == null ? null : delegate.beginPartialFlushEvent(); }

    @Override public void completePartialFlushEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.event.spi.AutoFlushEvent p1) { if (delegate != null) delegate.completePartialFlushEvent(p0, p1); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginDirtyCalculationEvent() { return delegate == null ? null : delegate.beginDirtyCalculationEvent(); }

    @Override public void completeDirtyCalculationEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1, org.hibernate.persister.entity.EntityPersister p2, org.hibernate.engine.spi.EntityEntry p3, int[] p4) { if (delegate != null) delegate.completeDirtyCalculationEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginPrePartialFlush() { return delegate == null ? null : delegate.beginPrePartialFlush(); }

    @Override public void completePrePartialFlush(org.hibernate.event.monitor.spi.DiagnosticEvent p0, org.hibernate.engine.spi.SharedSessionContractImplementor p1) { if (delegate != null) delegate.completePrePartialFlush(p0, p1); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginEntityInsertEvent() { return delegate == null ? null : delegate.beginEntityInsertEvent(); }

    @Override public void completeEntityInsertEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeEntityInsertEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginEntityUpdateEvent() { return delegate == null ? null : delegate.beginEntityUpdateEvent(); }

    @Override public void completeEntityUpdateEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeEntityUpdateEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginEntityUpsertEvent() { return delegate == null ? null : delegate.beginEntityUpsertEvent(); }

    @Override public void completeEntityUpsertEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeEntityUpsertEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginEntityDeleteEvent() { return delegate == null ? null : delegate.beginEntityDeleteEvent(); }

    @Override public void completeEntityDeleteEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeEntityDeleteEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginEntityLockEvent() { return delegate == null ? null : delegate.beginEntityLockEvent(); }

    @Override public void completeEntityLockEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, org.hibernate.LockMode p3, boolean p4, org.hibernate.engine.spi.SharedSessionContractImplementor p5) { if (delegate != null) delegate.completeEntityLockEvent(p0, p1, p2, p3, p4, p5); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginCollectionRecreateEvent() { return delegate == null ? null : delegate.beginCollectionRecreateEvent(); }

    @Override public void completeCollectionRecreateEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeCollectionRecreateEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginCollectionUpdateEvent() { return delegate == null ? null : delegate.beginCollectionUpdateEvent(); }

    @Override public void completeCollectionUpdateEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeCollectionUpdateEvent(p0, p1, p2, p3, p4); }

    @Override public org.hibernate.event.monitor.spi.DiagnosticEvent beginCollectionRemoveEvent() { return delegate == null ? null : delegate.beginCollectionRemoveEvent(); }

    @Override public void completeCollectionRemoveEvent(org.hibernate.event.monitor.spi.DiagnosticEvent p0, java.lang.Object p1, java.lang.String p2, boolean p3, org.hibernate.engine.spi.SharedSessionContractImplementor p4) { if (delegate != null) delegate.completeCollectionRemoveEvent(p0, p1, p2, p3, p4); }
}
