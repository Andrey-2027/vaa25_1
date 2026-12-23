package org.ipro.form.builder.layout;

import java.util.List;
import java.util.Objects;

/**
 * Узел разделителя ({@code horizontalSplit} / {@code verticalSplit}) с фиксированной
 * ориентацией, начальной долей первой панели (10..90%) и двумя упорядоченными панелями.
 *
 * <p>Списки {@code first} и {@code second} могут оказаться пустыми, если корректная декларация
 * содержала {@code remainingFields()}, раскрывшееся в ноль полей (обрабатывается правилами
 * видимости). Пустую декларацию стороны отклоняет сам DSL {@link Layout}.</p>
 */
public record SplitNode(
        String id,
        String title,
        GroupOrientation orientation,
        int position,
        String height,
        List<LayoutNode> first,
        List<LayoutNode> second) implements LayoutNode {

    public static final int MIN_POSITION = 10;
    public static final int MAX_POSITION = 90;

    /** Роль стороны разделителя в соответствии с его ориентацией. */
    public enum PaneRole {
        LEFT("left", GroupOrientation.HORIZONTAL, true),
        RIGHT("right", GroupOrientation.HORIZONTAL, false),
        TOP("top", GroupOrientation.VERTICAL, true),
        BOTTOM("bottom", GroupOrientation.VERTICAL, false);

        private final String addressSuffix;
        private final GroupOrientation orientation;
        private final boolean first;

        PaneRole(String addressSuffix, GroupOrientation orientation, boolean first) {
            this.addressSuffix = addressSuffix;
            this.orientation = orientation;
            this.first = first;
        }

        public String addressSuffix() {
            return addressSuffix;
        }

        public GroupOrientation orientation() {
            return orientation;
        }

        public boolean isFirst() {
            return first;
        }

        public static PaneRole forSuffix(String suffix) {
            if (suffix == null) {
                return null;
            }
            for (PaneRole role : values()) {
                if (role.addressSuffix.equals(suffix)) {
                    return role;
                }
            }
            return null;
        }
    }

    public SplitNode {
        if (id != null && id.isBlank()) {
            throw new IllegalArgumentException("Split id must not be blank");
        }
        Objects.requireNonNull(orientation, "Split orientation");
        if (position < MIN_POSITION || position > MAX_POSITION) {
            throw new IllegalArgumentException(
                    "Split position must be between " + MIN_POSITION + " and " + MAX_POSITION
                            + " inclusive, got " + position);
        }
        if (height != null && height.isBlank()) {
            throw new IllegalArgumentException("Split height must not be blank");
        }
        first = List.copyOf(Objects.requireNonNull(first, "Split first pane"));
        second = List.copyOf(Objects.requireNonNull(second, "Split second pane"));
    }

    public PaneRole firstRole() {
        return orientation == GroupOrientation.HORIZONTAL ? PaneRole.LEFT : PaneRole.TOP;
    }

    public PaneRole secondRole() {
        return orientation == GroupOrientation.HORIZONTAL ? PaneRole.RIGHT : PaneRole.BOTTOM;
    }
}
