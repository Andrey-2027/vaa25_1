package org.ipro.telemetry.core;

import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Database-specific policy for short consistent read-only transactions (history and registry).
 * <p>
 * The contract is deliberately narrower than "a Spring isolation level": a policy owns the
 * transaction template and may later use a vendor-specific snapshot mechanism. The current
 * PostgreSQL adapter uses {@code REPEATABLE READ} and H2 uses {@code SERIALIZABLE}; both keep
 * count and rows in one transaction. A future SQL Server adapter must implement the same
 * contract with its SNAPSHOT requirements (database option, connection-level isolation and
 * driver behaviour) instead of silently reusing one of these levels.
 * <p>
 * Each operation obtains a fresh template and runs only the server query inside it. The
 * transaction manager restores auto-commit, read-only and isolation when the transaction
 * completes, including after an exception. This is covered separately from the pool's own
 * reset so a future pool cannot hide a missing cleanup.
 */
interface HistoryReadPolicy {

    /** Diagnostic name of the selected policy, never shown as a vendor type in the UI. */
    String name();

    /** Isolation requested inside the transaction; also used by the cleanup checks. */
    int isolationLevel();

    /** A fresh template for one server query; the caller owns its lifecycle. */
    TransactionTemplate template(DataSource dataSource);

    /** Spring-isolation implementation used by the current PostgreSQL/H2 adapters. */
    final class Isolation implements HistoryReadPolicy {
        private final String name;
        private final int isolationLevel;

        Isolation(String name, int isolationLevel) {
            this.name = Objects.requireNonNull(name, "name");
            this.isolationLevel = isolationLevel;
        }

        @Override public String name() {
            return name;
        }

        @Override public int isolationLevel() {
            return isolationLevel;
        }

        @Override public TransactionTemplate template(DataSource dataSource) {
            var transaction = new TransactionTemplate(new JdbcTransactionManager(
                    Objects.requireNonNull(dataSource, "dataSource")));
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            transaction.setReadOnly(true);
            transaction.setIsolationLevel(isolationLevel);
            return transaction;
        }
    }
}
