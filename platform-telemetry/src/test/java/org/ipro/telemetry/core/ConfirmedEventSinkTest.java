package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.time.Instant;
import javax.sql.DataSource;
import org.ipro.telemetry.api.EventType;
import org.ipro.telemetry.api.TelemetryEvent;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.UnexpectedRollbackException;

class ConfirmedEventSinkTest {
    @Test void onlyOneInsertedRowAndSuccessfulCommitConfirmTheWrite() throws Exception {
        var fixture=new Fixture(1);
        try (var sink=fixture.sink()) {
            assertThat(sink.acceptDurableConfirmed(event())).isTrue();
            verify(fixture.transactions).commit(fixture.status);
            assertThat(sink.getState().writtenEvents()).isEqualTo(1);
            assertThat(sink.getState().failedBatches()).isZero();
        }
    }
    @Test void zeroInsertedRowsAreRolledBackAndReportedToHealth() throws Exception {
        var fixture=new Fixture(0);
        try (var sink=fixture.sink()) {
            assertThat(sink.acceptDurableConfirmed(event())).isFalse();
            verify(fixture.transactions).rollback(fixture.status);
            assertThat(sink.getState().writtenEvents()).isZero();
            assertThat(sink.getState().failedBatches()).isEqualTo(1);
        }
    }
    @Test void commitFailureAndClosedSinkNeverConfirmAnEvent() throws Exception {
        var fixture=new Fixture(1);
        doThrow(new UnexpectedRollbackException("test commit failure")).when(fixture.transactions).commit(fixture.status);
        var sink=fixture.sink();
        try {
            assertThat(sink.acceptDurableConfirmed(event())).isFalse();
            assertThat(sink.getState().writtenEvents()).isZero();
            assertThat(sink.getState().failedBatches()).isEqualTo(1);
        } finally { sink.close(); }
        assertThat(sink.acceptDurableConfirmed(event())).isFalse();
        assertThat(sink.getState().writtenEvents()).isZero();
    }
    private TelemetryEvent event() {
        return new TelemetryEvent(EventType.SECURITY,"INFO",Instant.now(),null,null,"operator",null,
                "TraceControl.REQUESTED",null,null,null,null,false,null,null);
    }
    private static final class Fixture {
        final JdbcTemplate jdbc=mock(JdbcTemplate.class);
        final PlatformTransactionManager transactions=mock(PlatformTransactionManager.class);
        final TransactionStatus status=mock(TransactionStatus.class);
        Fixture(int changed) throws Exception {
            var source=mock(DataSource.class); var connection=mock(Connection.class); var metadata=mock(DatabaseMetaData.class);
            when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(connection.getMetaData()).thenReturn(metadata); when(source.getConnection()).thenReturn(connection);
            when(jdbc.getDataSource()).thenReturn(source); when(jdbc.update(anyString(),any(Object[].class))).thenReturn(changed);
            when(transactions.getTransaction(any())).thenReturn(status);
        }
        AsyncEventSink sink() { return new AsyncEventSink(jdbc,transactions,64); }
    }
}
