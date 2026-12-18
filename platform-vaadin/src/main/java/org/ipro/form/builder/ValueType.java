package org.ipro.form.builder;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** Value checking and independent dirty snapshots for a declarative external editor. */
public final class ValueType<V> {
    private final Class<?> type;
    private final Function<V, Object> snapshot;
    private final UnaryOperator<V> copy;
    private final java.util.function.Consumer<Object> check;

    private ValueType(Class<?> type, Function<V, Object> snapshot, UnaryOperator<V> copy, java.util.function.Consumer<Object> check) {
        this.type = Objects.requireNonNull(type);
        this.snapshot = snapshot;
        this.copy = copy;
        this.check = check;
    }

    public static <V> ValueType<V> of(Class<V> type) {
        if (!immutable(type)) throw new IllegalArgumentException("Mutable value type requires ValueType.copied: " + type.getName());
        return new ValueType<>(type, value -> value, UnaryOperator.identity(), value -> { });
    }

    public static <V> ValueType<V> copied(Class<V> type, UnaryOperator<V> copy) {
        Objects.requireNonNull(copy);
        UnaryOperator<V> independent = value -> {
            if (value == null) return null;
            V result = Objects.requireNonNull(copy.apply(value), "Snapshot must not be null");
            if (!type.isInstance(result) || (!immutable(type) && result == value))
                throw new IllegalArgumentException("Snapshot must be an independent " + type.getName());
            return result;
        };
        return new ValueType<>(type, independent::apply, independent, value -> { });
    }

    public static <E, K> ValueType<Set<E>> set(Class<E> elementType, Function<E, K> identity) {
        Objects.requireNonNull(elementType); Objects.requireNonNull(identity);
        Function<Set<E>, Object> keys = values -> {
            if (values == null) return null;
            var result = new HashSet<K>();
            for (Object value : values) {
                if (!elementType.isInstance(value))
                    throw new IllegalArgumentException("Set element must be " + elementType.getName());
                E element = elementType.cast(value);
                K key = identity.apply(element);
                if (key == null || !immutable(key.getClass()) || !Objects.equals(key, identity.apply(element)))
                    throw new IllegalArgumentException("Set identity must be stable, immutable and non-null");
                if (!result.add(key)) throw new IllegalArgumentException("Duplicate Set identity");
            }
            return Set.copyOf(result);
        };
        return new ValueType<>(Set.class, keys, values -> values == null ? null : new LinkedHashSet<>(values), value -> {
            if (value != null) {
                @SuppressWarnings("unchecked") Set<E> values = (Set<E>) value;
                keys.apply(values);
            }
        });
    }

    V checked(Object value) {
        if (value != null && !type.isInstance(value))
            throw new IllegalArgumentException("Expected value type " + type.getName());
        check.accept(value);
        @SuppressWarnings("unchecked") V result = (V) value;
        return result;
    }

    Object snapshot(V value) { return snapshot.apply(checked(value)); }
    V copy(V value) { return checked(copy.apply(checked(value))); }
    boolean isString() { return type == String.class; }

    private static boolean immutable(Class<?> type) {
        return type == String.class || type == Boolean.class || type == Character.class
            || type == Byte.class || type == Short.class || type == Integer.class || type == Long.class
            || type == Float.class || type == Double.class || type == BigDecimal.class || type == BigInteger.class
            || type == UUID.class || type.isEnum()
            || Set.of(java.time.LocalDate.class, java.time.LocalTime.class, java.time.LocalDateTime.class,
                java.time.Instant.class, java.time.OffsetDateTime.class, java.time.OffsetTime.class,
                java.time.ZonedDateTime.class, java.time.Duration.class, java.time.Period.class,
                java.time.Year.class, java.time.YearMonth.class, java.time.MonthDay.class).contains(type);
    }
}
