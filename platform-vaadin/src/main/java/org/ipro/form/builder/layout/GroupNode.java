package org.ipro.form.builder.layout;

import java.util.List;
import java.util.Objects;

/**
 * Упорядоченная группа дочерних узлов компоновки ({@code horizontal} / {@code vertical}).
 *
 * <p>Режим распределения ширины {@link HorizontalMode} относится только к горизонтальной группе
 * и по умолчанию равен {@link HorizontalMode#FILL}. Для вертикальной группы значение должно быть
 * {@code null}.</p>
 */
public record GroupNode(
        String id,
        String title,
        GroupOrientation orientation,
        HorizontalMode horizontalMode,
        List<LayoutNode> children) implements LayoutNode {

    /** Способ распределения свободной ширины в строке горизонтальной группы. */
    public enum HorizontalMode {
        /** Распределять свободное место между растягиваемыми элементами поровну (по умолчанию). */
        FILL,
        /** Размещать элементы рядом от начала строки, оставляя свободное место справа. */
        COMPACT
    }

    public GroupNode {
        if (id != null && id.isBlank()) {
            throw new IllegalArgumentException("Group id must not be blank");
        }
        Objects.requireNonNull(orientation, "Group orientation");
        if (orientation == GroupOrientation.HORIZONTAL) {
            horizontalMode = horizontalMode == null ? HorizontalMode.FILL : horizontalMode;
        } else if (horizontalMode != null) {
            throw new IllegalArgumentException("Horizontal mode applies only to horizontal groups");
        }
        children = List.copyOf(Objects.requireNonNull(children, "Group children"));
    }

    public GroupNode(GroupOrientation orientation, List<LayoutNode> children) {
        this(null, null, orientation, orientation == GroupOrientation.HORIZONTAL ? HorizontalMode.FILL : null, children);
    }

    public GroupNode(String id, GroupOrientation orientation, List<LayoutNode> children) {
        this(id, null, orientation, orientation == GroupOrientation.HORIZONTAL ? HorizontalMode.FILL : null, children);
    }
}
