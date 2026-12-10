package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import static org.mockito.Mockito.*;

class FieldAuditSearchValuesTest {
    @Test void extractionFollowsTheSharedCorpus() throws Exception {
        // Keep source number lexemes when passing the corpus payload to the real parser.
        var json=new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
        var corpus=json.readTree(getClass().getResourceAsStream("/history-search-cases.json"));
        for(JsonNode c:corpus.path("cases")) {
            String payload=json.writeValueAsString(corpus.path("payloads").path(c.path("source").asText()));
            assertThat(FieldAuditSearchValues.matches(payload,text(c,"field"),text(c,"value"),text(c,"quick")))
                    .as(c.toString()).isEqualTo(c.path("expected").asBoolean());
        }
    }

    @Test void invalidDocumentsAreNotReportedAsNoMatches() {
        for(String payload:new String[]{"null","{}","[","[] trailing"})
            assertThatThrownBy(()->FieldAuditSearchValues.matches(payload,"status",null,null)).isInstanceOf(SQLException.class);
        assertThatThrownBy(()->FieldAuditSearchValues.matches(null,"status",null,null)).isInstanceOf(SQLException.class);
    }

    @Test void unsafeAliasOversizedInputAndUnknownProductsFailExplicitly() throws Exception {
        var sql=FieldAuditSearchSql.postgresql();
        assertThatThrownBy(()->sql.predicate("l; DROP TABLE history",null,"x",null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->sql.predicate("l",null,"x".repeat(513),null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(sql.predicate("l",null,"' OR true --",null).sql()).doesNotContain("' OR true --");
        for(String product:new String[]{"PostgreSQL","H2","Microsoft SQL Server","Unknown"}) {
            var connection=mock(Connection.class);var metadata=mock(DatabaseMetaData.class);
            when(connection.getMetaData()).thenReturn(metadata);when(metadata.getDatabaseProductName()).thenReturn(product);
            var dialect=TelemetrySqlDialect.detect(connection);
            if(product.equals("PostgreSQL")) {
                assertThat(dialect.requireHistorySearch()).isNotNull();
                assertThat(dialect.requireHistoryReadPolicy().isolationLevel())
                        .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            } else if(product.equals("H2")) {
                assertThat(dialect.requireHistorySearch()).isNotNull();
                assertThat(dialect.requireHistoryReadPolicy().isolationLevel())
                        .isEqualTo(TransactionDefinition.ISOLATION_SERIALIZABLE);
            } else {
                assertThatThrownBy(dialect::requireHistorySearch).isInstanceOf(IllegalStateException.class).hasMessageContaining(product);
                assertThatThrownBy(dialect::requireHistoryReadPolicy).isInstanceOf(IllegalStateException.class).hasMessageContaining(product);
            }
        }
    }

    private static String text(JsonNode c,String field){return c.path(field).isTextual()?c.path(field).textValue():null;}
}
