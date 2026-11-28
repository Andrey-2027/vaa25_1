package org.ipro.telemetry.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

class ErrorDetailsTest {
    @Test
    void capturesRootSqlStateAndApplicationLocationThroughWrappers() {
        var root = new SQLException("duplicate key", "23505");
        root.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.postgresql.core.QueryExecutor", "execute", "QueryExecutor.java", 20)
        });
        var failure = new IllegalStateException("save failed", root);
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.springframework.Proxy", "invoke", "Proxy.java", 12),
                new StackTraceElement("com.example.forms.ItemForm", "save", "ItemForm.java", 15)
        });

        var details = ErrorDetails.capture(failure);
        assertThat(details.causes()).extracting(ErrorDetails.Cause::type)
                .containsExactly(IllegalStateException.class.getName(), SQLException.class.getName());
        assertThat(details.rootCauseType()).isEqualTo(SQLException.class.getName());
        assertThat(details.diagnosticCode()).isEqualTo("23505");
        assertThat(details.codeSource()).isEqualTo("SQLSTATE");
        assertThat(details.location()).isEqualTo(new ErrorDetails.Location("com.example.forms.ItemForm", "save"));
        assertThat(details.causes().getLast().stack()).containsExactly(
                "org.postgresql.core.QueryExecutor.execute(QueryExecutor.java:20)");
        assertThat(OperationDetailsReader.readError(details.standalonePayload())).isEqualTo(details);
    }

    @Test
    void recognizesACycleWithoutClaimingARootCause() {
        var first = new IllegalStateException("first");
        var second = new IllegalArgumentException("second", first);
        first.initCause(second);
        var details = ErrorDetails.capture(first);

        assertThat(details.causeCycle()).isTrue();
        assertThat(details.rootCauseType()).isNull();
        assertThat(details.causes()).extracting(ErrorDetails.Cause::message).containsExactly("first", "second");
    }

    @Test
    void aBrokenCauseAccessorDoesNotDiscardTheOuterError() {
        var failure = new IllegalArgumentException("outer") {
            @Override public synchronized Throwable getCause() {
                throw new IllegalStateException("broken cause");
            }
        };
        var details = ErrorDetails.capture(failure);
        assertThat(details.causes()).extracting(ErrorDetails.Cause::message).containsExactly("outer");
        assertThat(details.causesTruncated()).isTrue();
        assertThat(details.causeCycle()).isFalse();
        assertThat(details.rootCauseType()).isNull();
    }

    @Test
    void retainsKnownRootWhenMiddleCausesAreOmittedAndStopsAtTheTraversalLimit() {
        Throwable failure = new SQLException("root", "23514");
        for (int index = 0; index < 10; index++) {
            failure = new IllegalArgumentException("wrapper " + index, failure);
        }
        var details = ErrorDetails.capture(failure);
        assertThat(details.causesTruncated()).isTrue();
        assertThat(details.causes()).hasSize(6);
        assertThat(details.causes().getLast().message()).isEqualTo("root");
        assertThat(details.rootCauseType()).isEqualTo(SQLException.class.getName());

        for (int index = 0; index < 40; index++) {
            failure = new IllegalStateException("another wrapper", failure);
        }
        var bounded = ErrorDetails.capture(failure);
        assertThat(bounded.causesTruncated()).isTrue();
        assertThat(bounded.rootCauseType()).isNull();
        assertThat(bounded.diagnosticCode()).isNull();
    }

    @Test
    void limitsMessagesAndStackAndWritesBoundedUtf8Json() {
        String message = "я".repeat(319) + "😀" + "long text";
        String escaped = String.valueOf((char) 1).repeat(1500);
        var frames = new StackTraceElement[20];
        java.util.Arrays.fill(frames, new StackTraceElement("org.example.Application", "run", escaped, 1));
        var failure = new IllegalStateException(message);
        failure.setStackTrace(frames);
        Throwable head = failure;
        for (int index = 0; index < 5; index++) {
            head = new IllegalStateException(escaped, head);
            head.setStackTrace(frames);
        }

        var details = ErrorDetails.capture(head);
        assertThat(details.textTruncated()).isTrue();
        assertThat(details.stackTruncated()).isTrue();
        assertThat(details.causes().getLast().message()).isEqualTo("я".repeat(319));
        assertThat(details.causes().getLast().stack()).hasSize(6);
        String json = details.standalonePayload();
        assertThat(json.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(20_000);
        var read = OperationDetailsReader.readError(json);
        assertThat(read.rootCauseType()).isEqualTo(IllegalStateException.class.getName());
        assertThat(read.stackTruncated()).isTrue();
    }
}
