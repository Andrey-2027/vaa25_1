package org.ipro.telemetry.core;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.TransactionSystemException;

/** Command-owner policy input. Classification does not authorize replay of a local effect. */
final class SessionCommandFailures {
    enum Kind {
        PROTOCOL, CONNECTION, DEADLOCK, SERIALIZATION, UNIQUE, CONSTRAINT, LOCK_TIMEOUT, QUERY_TIMEOUT, UNKNOWN_COMMIT, OTHER;
        boolean retryAdmission() { return this == DEADLOCK || this == SERIALIZATION; }
        boolean uncertain() { return this == CONNECTION || this == UNKNOWN_COMMIT; }
    }
    private SessionCommandFailures() { }

    static Kind classify(Throwable failure, String product) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        var pending = new ArrayDeque<Throwable>(); pending.add(failure);
        var found = java.util.EnumSet.noneOf(Kind.class);
        while (!pending.isEmpty()) {
            Throwable item = pending.removeFirst();
            if (!visited.add(item)) continue;
            if (item instanceof SessionCommandProtocolException) return Kind.PROTOCOL;
            if (item.getCause() != null) pending.add(item.getCause());
            if (item instanceof TransactionSystemException transaction && transaction.getOriginalException() != null)
                pending.add(transaction.getOriginalException());
            if (item instanceof SQLException sql) {
                if (sql.getNextException() != null) pending.add(sql.getNextException());
                String state = sql.getSQLState();
                if (state != null) {
                    if (state.startsWith("08") || "PostgreSQL".equals(product) && Set.of("57P01", "57P02", "57P03").contains(state)) found.add(Kind.CONNECTION);
                    if ("40001".equals(state)) found.add(Kind.SERIALIZATION);
                    if ("23505".equals(state)) found.add(Kind.UNIQUE);
                    else if (state.startsWith("23")) found.add(Kind.CONSTRAINT);
                    if ("PostgreSQL".equals(product) && "40P01".equals(state)) found.add(Kind.DEADLOCK);
                    if ("H2".equals(product) && sql.getErrorCode() == 40001) found.add(Kind.DEADLOCK);
                    if ("PostgreSQL".equals(product) && "55P03".equals(state)
                            || "H2".equals(product) && sql.getErrorCode() == 50200) found.add(Kind.LOCK_TIMEOUT);
                    if ("57014".equals(state)) found.add(Kind.QUERY_TIMEOUT);
                }
            }
            if (item instanceof SQLTimeoutException || item instanceof QueryTimeoutException) found.add(Kind.QUERY_TIMEOUT);
            if (item instanceof DuplicateKeyException) found.add(Kind.UNIQUE);
            if (item instanceof DataAccessResourceFailureException || item instanceof TransientDataAccessResourceException
                    || item instanceof RecoverableDataAccessException) found.add(Kind.CONNECTION);
            if (item instanceof TransactionSystemException) found.add(Kind.UNKNOWN_COMMIT);
        }
        // A broken connection can hide a committed outcome. A constraint error must not become a UNIQUE replay.
        for (Kind kind : new Kind[]{Kind.CONNECTION, Kind.CONSTRAINT, Kind.DEADLOCK, Kind.SERIALIZATION,
                Kind.LOCK_TIMEOUT, Kind.QUERY_TIMEOUT, Kind.UNIQUE, Kind.UNKNOWN_COMMIT})
            if (found.contains(kind)) return kind;
        return Kind.OTHER;
    }
}
