package org.ipro.telemetry.config;

import java.util.ArrayList;
import java.util.List;
import jakarta.persistence.EntityManagerFactory;
import org.ipro.telemetry.core.Operation;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.TelemetryService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FieldAuditSelfTestMeasurementTest {
    @Test void missingOrInvalidAuditAndQueryFailureAreRecordedAsFailures() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), eq("12")))
                .thenReturn(List.of(), List.of("[]"))
                .thenThrow(new IllegalStateException("query failure"));
        List<Operation> operations = new ArrayList<>();
        var selfTest = selfTest(jdbc, operations);
        var verify = FieldAuditSelfTest.class.getDeclaredMethod("verify", String.class, Object.class);
        verify.setAccessible(true);
        for (int i = 0; i < 3; i++) verify.invoke(selfTest, "key", 12L);
        assertThat(operations).hasSize(3).allSatisfy(op -> {
            assertThat(op.isFailed()).isTrue();
            assertThat(op.getErrorMessage()).isNotBlank();
        });
    }

    @Test void successfulVerificationDoesNotCreateAnAction() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), eq("12")))
                .thenReturn(List.of("{\"stringValue\":{\"old\":\"before\",\"new\":\"after\"}}"));
        List<Operation> operations = new ArrayList<>();
        var verify = FieldAuditSelfTest.class.getDeclaredMethod("verify", String.class, Object.class);
        verify.setAccessible(true);
        verify.invoke(selfTest(jdbc, operations), "key", 12L);
        assertThat(operations).isEmpty();
    }

    private FieldAuditSelfTest selfTest(JdbcTemplate jdbc, List<Operation> operations) {
        var context = new OperationContext(new PerfCounterStore(60), () -> "test", operations::add, 500);
        return new FieldAuditSelfTest(mock(EntityManagerFactory.class), mock(PlatformTransactionManager.class),
                new TelemetryService(context), jdbc);
    }
}
