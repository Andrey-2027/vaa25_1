package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import org.junit.jupiter.api.Test;

class MaintenancePolicyDialectTest {
    @Test void unsupportedProductHasNoMaintenanceSqlFallback() throws Exception {
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        for (String product : new String[] {"Microsoft SQL Server", "unlisted", null}) {
            when(metadata.getDatabaseProductName()).thenReturn(product);
            var dialect = TelemetrySqlDialect.detect(connection);
            assertThatThrownBy(dialect::requireMaintenancePolicy).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Unsupported database for maintenance policy");
        }
    }
}
