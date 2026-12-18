package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.TransactionSystemException;

class SessionCommandFailuresTest {
    @Test void databaseSignalsAreDistinctAndOnlyRollbackConflictsAuthorizeAdmissionReplay() {
        String[][] cases = {{"23505","UNIQUE"},{"23503","CONSTRAINT"},{"23514","CONSTRAINT"},
                {"40P01","DEADLOCK"},{"40001","SERIALIZATION"},{"55P03","LOCK_TIMEOUT"},
                {"57014","QUERY_TIMEOUT"},{"08006","CONNECTION"},{"57P01","CONNECTION"},{"XX000","OTHER"}};
        for (var entry : cases) {
            var kind = SessionCommandFailures.classify(new SQLException("localized text is irrelevant", entry[0]), "PostgreSQL");
            assertThat(kind.name()).isEqualTo(entry[1]);
            assertThat(kind.retryAdmission()).isEqualTo(entry[1].equals("DEADLOCK") || entry[1].equals("SERIALIZATION"));
        }
        assertThat(SessionCommandFailures.classify(new SQLException("wait", "HYT00",50200), "H2").name()).isEqualTo("LOCK_TIMEOUT");
        assertThat(SessionCommandFailures.classify(new SQLException("deadlock", "40001",40001), "H2").name()).isEqualTo("DEADLOCK");
        assertThat(SessionCommandFailures.classify(new SQLException("wait", "HYT00",50200), "unlisted").name()).isEqualTo("OTHER");
        assertThat(SessionCommandFailures.classify(new SQLTimeoutException(), null).name()).isEqualTo("QUERY_TIMEOUT");
        assertThat(SessionCommandFailures.classify(new SQLException("deadlock", "40P01"), "unlisted").name()).isEqualTo("OTHER");
    }
    @Test void walksNestedAndNextExceptionsWithoutLoopingOrMistakingConstraintForUnique() {
        var root = new SQLException("wrapper"); var actual = new SQLException("constraint", "23514");
        root.setNextException(actual); actual.initCause(root);
        assertThat(SessionCommandFailures.classify(new DuplicateKeyException("misleading wrapper", root), "PostgreSQL").name()).isEqualTo("CONSTRAINT");
        var commit = new TransactionSystemException("commit", new SQLException("connection", "08006"));
        assertThat(SessionCommandFailures.classify(commit, "PostgreSQL").name()).isEqualTo("CONNECTION");
        assertThat(SessionCommandFailures.classify(new TransactionSystemException("commit"), null).name()).isEqualTo("UNKNOWN_COMMIT");
    }
    @Test void protocolIsNeverReportedAsSerializationEvenWhenWrappedWithDatabaseFailures() {
        var protocol = new SessionCommandProtocolException("identity mismatch");
        var sql = new SQLException("wrapper", "40001", protocol);
        assertThat(SessionCommandFailures.classify(new TransactionSystemException("transaction",sql), "PostgreSQL").name()).isEqualTo("PROTOCOL");
    }
}
