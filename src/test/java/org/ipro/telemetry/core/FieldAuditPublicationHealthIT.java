package org.ipro.telemetry.core;

import org.ipro.telemetry.api.FieldChangeRecord;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Сбой публикации аудита после commit не откатывает бизнес-изменение, но обязан быть виден в health sink. */
class FieldAuditPublicationHealthIT {

    @Test
    void failedDurablePublicationIsReflectedInSinkState() {
        var source = new DriverManagerDataSource(
            "jdbc:h2:mem:audit_health_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        // Таблицы entity_change_log нет: запись обязана отказать и попасть в health, а не в исключение.
        var jdbc = new JdbcTemplate(source);
        try (var sink = new AsyncEventSink(jdbc, new DataSourceTransactionManager(source), 8)) {
            FieldAuditBridge.publishAfterCommit(new FieldChangeRecord(Instant.now(), "UPDATE",
                "HealthFixture", "1", "user", null, 1,
                "[{\"field\":\"name\",\"old\":\"a\",\"new\":\"b\"}]"), sink);
            sink.flush();
            assertThat(sink.getState().failedBatches()).isEqualTo(1);
            assertThat(sink.getState().writtenFieldChanges()).isZero();
        }
    }
}
