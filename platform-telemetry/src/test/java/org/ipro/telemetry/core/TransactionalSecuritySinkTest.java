package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.time.Instant;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.TelemetryEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class TransactionalSecuritySinkTest {
    @AfterEach void clear() { TransactionSynchronizationManager.clear(); }

    @Test void requiresWritableLocalTransactionAndSecurityEventWithoutStartingAnotherTransaction() throws Exception {
        var f = new Fixture(1);
        try (var sink = f.sink()) {
            assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isFalse();
            f.begin();
            try {
                TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
                assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isFalse();
                TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
                assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.ERROR))).isFalse();
                assertThat(sink.acceptSecurityInCurrentTransaction(null)).isFalse();
                when(f.connection.getAutoCommit()).thenReturn(true);
                assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isFalse();
                verify(f.jdbc, never()).update(anyString(), any(Object[].class));
                verifyNoInteractions(f.manager);
            } finally { f.complete(TransactionSynchronization.STATUS_ROLLED_BACK); }
        }
    }

    @Test void countsWrittenOnlyAfterCommitAndPreservesOuterLoggingGuard() throws Exception {
        var f = new Fixture(1);
        try (var sink = f.sink()) {
            f.begin();
            try {
                TelemetryGuard.insideLogging(() -> {
                    assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isTrue();
                    assertThat(TelemetryGuard.isInsideLogging()).isTrue();
                });
                assertThat(sink.getState().writtenEvents()).isZero();
            } finally { f.complete(TransactionSynchronization.STATUS_COMMITTED); }
            assertThat(sink.getState().writtenEvents()).isEqualTo(1);
            verifyNoInteractions(f.manager);
        }
    }

    @Test void rollbackAndUnknownCommitNeverCountAsConfirmedWrites() throws Exception {
        var f = new Fixture(1);
        try (var sink = f.sink()) {
            f.begin();
            try { assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isTrue(); }
            finally { f.complete(TransactionSynchronization.STATUS_ROLLED_BACK); }
            assertThat(sink.getState().writtenEvents()).isZero();
            f.begin();
            try { assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isTrue(); }
            finally { f.complete(TransactionSynchronization.STATUS_UNKNOWN); }
            assertThat(sink.getState().writtenEvents()).isZero();
            assertThat(sink.getState().failedBatches()).isEqualTo(1);
        }
    }

    @Test void zeroInsertPropagatesFailureAndClosedSinkRefusesNewWrites() throws Exception {
        var f = new Fixture(0);
        var sink = f.sink();
        try {
            f.begin();
            try {
                assertThatThrownBy(() -> sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY)))
                        .isInstanceOf(IllegalStateException.class);
            } finally { f.complete(TransactionSynchronization.STATUS_ROLLED_BACK); }
            assertThat(sink.getState().failedBatches()).isEqualTo(1);
        } finally { sink.close(); }
        f.begin();
        try { assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isFalse(); }
        finally { f.complete(TransactionSynchronization.STATUS_ROLLED_BACK); }
    }

    @Test void shutdownTracksAnAcceptedTransactionalWriteUntilCompletion() throws Exception {
        var f = new Fixture(1);
        try (var sink = f.sink()) {
            f.begin();
            try {
                assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isTrue();
                sink.shutdownBefore(System.nanoTime());
                assertThat(sink.getState().lastError()).contains("1 direct writes in flight");
                assertThat(sink.acceptSecurityInCurrentTransaction(event(EventType.SECURITY))).isFalse();
            } finally { f.complete(TransactionSynchronization.STATUS_COMMITTED); }
            assertThat(sink.getState().writtenEvents()).isEqualTo(1);
        }
    }

    private static TelemetryEvent event(EventType type) {
        return new TelemetryEvent(type, "INFO", Instant.now(), null, null, "admin", null,
                "MaintenancePolicy.CHANGED", "MAINTENANCE", "1", null, null, false, null, null);
    }

    private static final class Fixture {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final JdbcTemplate jdbc = mock(JdbcTemplate.class);
        final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        Fixture(int changed) throws Exception {
            var metadata = mock(DatabaseMetaData.class);
            when(connection.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(source.getConnection()).thenReturn(connection);
            when(jdbc.getDataSource()).thenReturn(source);
            when(jdbc.update(anyString(), any(Object[].class))).thenReturn(changed);
        }
        AsyncEventSink sink() { return new AsyncEventSink(jdbc, manager, 64); }
        void begin() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.bindResource(source, new ConnectionHolder(connection));
        }
        void complete(int status) {
            for (var hook : TransactionSynchronizationManager.getSynchronizations()) hook.afterCompletion(status);
            TransactionSynchronizationManager.unbindResource(source);
            TransactionSynchronizationManager.clear();
        }
    }
}
