package org.ipro.form.builder;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ValueTypeTest {
    record Row(Long id, String label) { }
    @Test void setSnapshotDoesNotShareMutableInputAndUsesLogicalIdentity() {
        var type = ValueType.set(Row.class, Row::id);
        var values = new HashSet<>(Set.of(new Row(1L, "First")));
        Object baseline = type.snapshot(values);
        values.add(new Row(2L, "Second"));
        assertThat(type.snapshot(values)).isNotEqualTo(baseline);
        assertThat(type.snapshot(Set.of(new Row(1L, "Another instance")))).isEqualTo(baseline);
    }
    @Test void setRejectsWrongElementsNullDuplicateOrMutableIdentityWithoutPrintingValues() {
        var type = ValueType.set(Row.class, Row::id);
        assertThatThrownBy(() -> type.checked(Set.of("secret"))).hasMessageContaining("Set element").hasMessageNotContaining("secret");
        assertThatThrownBy(() -> type.snapshot(Set.of(new Row(null, "x")))).hasMessageContaining("non-null");
        assertThatThrownBy(() -> type.snapshot(Set.of(new Row(1L, "x"), new Row(1L, "y")))).hasMessageContaining("Duplicate");
        var mutable = ValueType.set(Row.class, row -> new Date());
        assertThatThrownBy(() -> mutable.snapshot(Set.of(new Row(1L, "x")))).hasMessageContaining("immutable");
    }
    @Test void immutableScalarChecksRuntimeTypeAndKeepsExistingBigDecimalEqualsSemantics() {
        var type = ValueType.of(BigDecimal.class);
        assertThat(type.snapshot(new BigDecimal("1.0"))).isNotEqualTo(type.snapshot(new BigDecimal("1.00")));
        assertThatThrownBy(() -> type.checked("secret")).hasMessageContaining("BigDecimal").hasMessageNotContaining("secret");
        assertThatThrownBy(() -> ValueType.of(Date.class)).hasMessageContaining("copied");
    }
    @Test void copiedMutableValueHasIndependentBaselineAndRejectsAliasingCopy() {
        var type = ValueType.copied(Date.class, value -> new Date(value.getTime()));
        var value = new Date(1); Object baseline = type.snapshot(value); value.setTime(2);
        assertThat(type.snapshot(value)).isNotEqualTo(baseline);
        assertThatThrownBy(() -> ValueType.copied(Date.class, date -> date).snapshot(value)).hasMessageContaining("independent");
    }
    @Test void unstableIdentityIsRejected() {
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var type = ValueType.set(Row.class, row -> sequence.incrementAndGet());
        assertThatThrownBy(() -> type.snapshot(Set.of(new Row(1L, "x")))).hasMessageContaining("stable");
    }
}
