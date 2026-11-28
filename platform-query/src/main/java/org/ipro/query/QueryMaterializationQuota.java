package org.ipro.query;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounds each user's live materialized results; there is no shared server limit. */
public final class QueryMaterializationQuota {
    private final int maxResultsPerUser;
    private final Map<String, Integer> byUser = new HashMap<>();
    private int retained;

    public QueryMaterializationQuota(int maxResultsPerUser) {
        if (maxResultsPerUser < 1) throw new IllegalArgumentException("User materialization limit must be positive");
        this.maxResultsPerUser = maxResultsPerUser;
    }

    /** Reserve before loading; the owner must close the reservation when discarding the result. */
    public synchronized Reservation acquire(String username) {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("Authenticated user required");
        int userResults = byUser.getOrDefault(username, 0);
        if (userResults >= maxResultsPerUser) {
            throw new QueryReadRefusedException(QueryReadRefusedException.Reason.MATERIALIZATION_LIMIT,
                    "Слишком много открытых результатов в памяти. Закройте другие списки или отчёты и выполните снова.");
        }
        retained++;
        byUser.put(username, userResults + 1);
        var released = new AtomicBoolean();
        return () -> {
            if (!released.compareAndSet(false, true)) return;
            synchronized (QueryMaterializationQuota.this) {
                retained--;
                byUser.computeIfPresent(username, (user, count) -> count == 1 ? null : count - 1);
            }
        };
    }

    public synchronized int retainedResults() {
        return retained;
    }

    @FunctionalInterface
    public interface Reservation extends AutoCloseable {
        @Override void close();
    }
}
