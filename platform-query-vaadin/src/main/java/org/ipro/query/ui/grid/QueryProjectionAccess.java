package org.ipro.query.ui.grid;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.ipro.filtergrid.FooterAggregateRequest;
import org.ipro.filtergrid.projection.*;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Adds document access to the existing data policy without replacing its RLS or quota. */
final class QueryProjectionAccess {
    private QueryProjectionAccess() { }

    static QueryProjectionSource.Prepared guard(QueryProjectionSource.Prepared prepared, Runnable access) {
        var delegate = prepared.strategy();
        var original = delegate.queryPolicy();
        var policy = new ProjectionQueryPolicy() {
            @Override public Object accessRevision() {
                access.run();
                return original.accessRevision();
            }
            @Override public <T> T materialize(Supplier<T> load) {
                access.run();
                return original.materialize(load);
            }
            @Override public <Q extends Query, T> T execute(EntityManager em, ProjectionDefinition definition,
                    String hql, Supplier<Q> prepare, Function<Q, T> read) {
                access.run();
                T result = original.execute(em, definition, hql, prepare, read);
                access.run();
                return result;
            }
        };
        // FilterGrid recognizes MaterializedStrategy to retain its base result and local filters.
        ExecutionStrategy strategy;
        if (delegate instanceof MaterializedStrategy) {
            strategy = new MaterializedStrategy(prepared.definition(), prepared.entityManager(), policy);
        } else if (delegate instanceof TupleStrategy) {
            strategy = new TupleStrategy(prepared.definition(), prepared.entityManager(), policy);
        } else {
            strategy = new ExecutionStrategy() {
                @Override public ProjectionDefinition definition() { return delegate.definition(); }
                @Override public ProjectionQueryPolicy queryPolicy() { return policy; }
                private <T> T checked(Supplier<T> read) {
                    access.run();
                    T result = read.get();
                    access.run();
                    return result;
                }
                @Override public long count(ExecutionContext context) { return checked(() -> delegate.count(context)); }
                @Override public List<?> fetch(ExecutionContext context) { return checked(() -> delegate.fetch(context)); }
                @Override public Object sum(ExecutionContext context, String column) {
                    return checked(() -> delegate.sum(context, column));
                }
                @Override public List<Object> aggregates(ExecutionContext context, List<FooterAggregateRequest> requests) {
                    return checked(() -> delegate.aggregates(context, requests));
                }
            };
        }
        return new QueryProjectionSource.Prepared(prepared.definition(), prepared.bindings(), strategy,
                prepared.entityManager(), prepared.inMemoryLimit(), prepared.reservation());
    }
}
