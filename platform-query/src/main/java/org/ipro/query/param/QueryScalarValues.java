package org.ipro.query.param;

import org.ipro.query.model.QueryScalarType;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** One conversion contract for form input, JSON constants and computed values. */
final class QueryScalarValues {
    private QueryScalarValues() { }

    static Object convert(QueryScalarType type, Object value, ZoneId zone) {
        if (value == null) return null;
        return switch (type) {
            case UNRESOLVED, ENUM -> value;
            case TEXT -> {
                if (!(value instanceof CharSequence)) throw new IllegalArgumentException("Expected text");
                yield value.toString();
            }
            case INTEGER -> decimal(value).longValueExact();
            case DECIMAL -> decimal(value);
            case BOOLEAN -> {
                if (value instanceof Boolean) yield value;
                if (value instanceof String text && (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false"))) {
                    yield Boolean.valueOf(text);
                }
                throw new IllegalArgumentException("Expected boolean");
            }
            case DATE -> {
                if (value instanceof LocalDate) yield value;
                if (value instanceof Instant instant) yield instant.atZone(zone).toLocalDate();
                if (value instanceof LocalDateTime time) yield time.toLocalDate();
                if (value instanceof String text) yield LocalDate.parse(text);
                throw new IllegalArgumentException("Expected date");
            }
            case DATETIME -> {
                if (value instanceof LocalDateTime) yield value;
                if (value instanceof Instant instant) yield LocalDateTime.ofInstant(instant, zone);
                if (value instanceof String text) yield LocalDateTime.parse(text);
                throw new IllegalArgumentException("Expected local date-time");
            }
        };
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal number) return number;
        if (value instanceof Number || value instanceof String) return new BigDecimal(value.toString());
        throw new IllegalArgumentException("Expected number");
    }
}
