package org.ipro.telemetry.core;

import org.hibernate.resource.jdbc.spi.StatementInspector;

/**
 * Проверки подготовленного SQL через {@link SqlStatementAuditBridge}. Фактическое
 * исполнение, текст и время учитываются JDBC-событиями.
 *
 * <p>D2 → D3 (пара `telemetry` + `rls`): раньше здесь стоял прямой вызов
 * {@code org.ipro.rls.RlsStatementGuard.inspect} — слой наблюдения не собирался без слоя
 * принуждения. Теперь конкретный наблюдатель приходит извне через мост
 * {@link SqlStatementAuditBridge}, а телеметрия о RLS не знает.</p>
 */
public final class SqlStatementInspector implements StatementInspector {

    @Override
    public String inspect(String sql) {
        if (sql == null) {
            return null;
        }
        SqlStatementAuditBridge.audit(sql);
        return sql;
    }
}
