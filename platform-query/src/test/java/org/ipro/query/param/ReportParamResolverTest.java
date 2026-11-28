package org.ipro.query.param;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.ipro.query.ReportContext;
import org.ipro.query.model.QueryComputedValue;
import org.ipro.query.model.QueryParameter;
import org.ipro.query.model.QueryParameterKind;
import org.ipro.query.model.QueryScalarType;
import org.ipro.query.model.QueryValueSource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ReportParamResolverTest {
    private final ReportParamResolver resolver = new ReportParamResolver(null, null, () -> "alice",
            mock(SessionFactoryImplementor.class), new ObjectMapper(), "ORG", ZoneId.of("Europe/Moscow"));
    private final ReportContext context = ReportContext.empty("alice", Instant.parse("2026-11-18T22:30:00Z"));

    private static QueryParameter parameter(String name, QueryParameterKind kind, QueryScalarType type,
                                            QueryValueSource source, String value, QueryComputedValue computed) {
        return new QueryParameter(name, name, name, kind, type, null, source, false, true, value, computed, null, 0);
    }

    @Test
    void emptyOptionalScalarAndRangeKeepExplicitNullBindings() {
        var scalar = new QueryParameter("workshop");
        var range = parameter("period", QueryParameterKind.RANGE, QueryScalarType.DATE,
                QueryValueSource.FORM, null, QueryComputedValue.NONE);
        var result = resolver.resolve(List.of(scalar, range), context, Map.of());
        assertThat(result.ok()).isTrue();
        assertThat(result.bindings()).containsOnlyKeys("workshop", "periodFrom", "periodTo")
                .containsEntry("workshop", null).containsEntry("periodFrom", null).containsEntry("periodTo", null);
        assertThatThrownBy(() -> result.bindings().put("other", 1)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(resolver.resolve(List.of(QueryParameter.required("workshop")), context, Map.of()).ok()).isFalse();
    }

    @Test
    void fixedDatesAndDecimalsHaveTheSameTypesAsFormValues() {
        var date = parameter("date", QueryParameterKind.SCALAR, QueryScalarType.DATE,
                QueryValueSource.FIXED, "\"2026-11-19\"", QueryComputedValue.NONE);
        var amount = parameter("amount", QueryParameterKind.SCALAR, QueryScalarType.DECIMAL,
                QueryValueSource.FIXED, "1234567890.1234567890123456789", QueryComputedValue.NONE);
        var result = resolver.resolve(List.of(date, amount), context, Map.of());
        assertThat(result.ok()).isTrue();
        assertThat(result.bindings()).containsEntry("date", LocalDate.of(2026, 11, 19))
                .containsEntry("amount", new BigDecimal("1234567890.1234567890123456789"));
    }

    @Test
    void nowUsesTheDeclaredTypeAndConfiguredZone() {
        var date = parameter("date", QueryParameterKind.SCALAR, QueryScalarType.DATE,
                QueryValueSource.COMPUTED, null, QueryComputedValue.NOW);
        var time = parameter("time", QueryParameterKind.SCALAR, QueryScalarType.DATETIME,
                QueryValueSource.COMPUTED, null, QueryComputedValue.NOW);
        var result = resolver.resolve(List.of(date, time), context, Map.of());
        assertThat(result.ok()).isTrue();
        assertThat(result.bindings()).containsEntry("date", LocalDate.of(2026, 11, 19))
                .containsEntry("time", LocalDateTime.of(2026, 11, 19, 1, 30));
    }

    @Test
    void partialFixedRangeKeepsTheAbsentBoundAndRejectsAnInvalidDate() {
        var range = parameter("period", QueryParameterKind.RANGE, QueryScalarType.DATE,
                QueryValueSource.FIXED, "[\"2026-11-19\",null]", QueryComputedValue.NONE);
        var result = resolver.resolve(List.of(range), context, Map.of());
        assertThat(result.bindings()).containsEntry("periodFrom", LocalDate.of(2026, 11, 19))
                .containsEntry("periodTo", null);
        var bad = parameter("date", QueryParameterKind.SCALAR, QueryScalarType.DATE,
                QueryValueSource.FIXED, "\"wrong\"", QueryComputedValue.NONE);
        assertThat(resolver.resolve(List.of(bad), context, Map.of()).ok()).isFalse();
    }

    @Test
    void integerDoesNotSilentlyRoundAFractionOrOverflow() {
        var integer = parameter("number", QueryParameterKind.SCALAR, QueryScalarType.INTEGER,
                QueryValueSource.FORM, null, QueryComputedValue.NONE);
        assertThat(resolver.resolve(List.of(integer), context, Map.of("number", new BigDecimal("1.5"))).ok()).isFalse();
        assertThat(resolver.resolve(List.of(integer), context, Map.of("number", "9223372036854775808")).ok()).isFalse();
        var fixed = parameter("number", QueryParameterKind.SCALAR, QueryScalarType.INTEGER,
                QueryValueSource.FIXED, "9223372036854775808", QueryComputedValue.NONE);
        assertThat(resolver.resolve(List.of(fixed), context, Map.of()).ok()).isFalse();
    }
}
