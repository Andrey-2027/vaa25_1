package org.ipro.telemetry.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Connection bounds shared by registry publication and read-only snapshots. */
final class RegistryConnections {
    private RegistryConnections() { }

    static void limitNetworkWait(Connection connection, int transactionSeconds) throws SQLException {
        int previous = connection.getNetworkTimeout();
        int budget = (int) Math.min(Integer.MAX_VALUE, TimeUnit.SECONDS.toMillis(transactionSeconds));
        if (previous > 0 && previous <= budget) return;
        connection.setNetworkTimeout(Runnable::run, budget);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                try {
                    if (!connection.isClosed()) connection.setNetworkTimeout(Runnable::run, previous);
                } catch (SQLException failure) {
                    LoggerFactory.getLogger("ipro.telemetry.registry").warn(
                            "Could not restore connection network timeout ({})", failure.getClass().getSimpleName());
                }
            }
        });
    }
}
