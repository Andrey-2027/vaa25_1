package org.ipro.form.builtin;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.HasValue;
import org.ipro.filtergrid.FieldFilter;
import org.ipro.filtergrid.FilterGrid;
import org.ipro.filtergrid.FilterSpecification;
import org.ipro.filtergrid.TextFilter;
import org.ipro.filtergrid.ValueSetFilter;
import org.ipro.filtergrid.filter.FilterNode;
import org.ipro.filtergrid.grouping.GroupValuesService;
import org.ipro.filtergrid.grouping.GroupableJpaFilterGrid;
import org.ipro.filtergrid.jpa.JpaFilterGrid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import java.util.*;
import java.util.function.*;

/** Proposals never change the effective query before the owner guard approves. */
final class ListFormJpaFilterGrid<T> extends JpaFilterGrid<T> implements ListForm.GuardedGrid<T> {
    private Gate<T> gate;
    ListFormJpaFilterGrid(Class<T> type, BiFunction<Specification<T>, Pageable, Page<T>> reader) { super(type, reader); }
    @Override public void guard(Consumer<Runnable> filter, Consumer<Runnable> refresh) {
        gate = new Gate<>(this, this::getFilterEntries, () -> super.buildSpecification(), () -> super.buildFilterTree(),
            () -> super.updateFilterFooter(), filter, refresh);
    }
    @Override public FilterSpecification<T> effective() { return buildSpecification(); }
    @Override public FilterNode filterTree() { return gate == null ? buildFilterTree() : gate.node; }
    @Override protected FilterSpecification<T> buildSpecification() { return gate == null ? super.buildSpecification() : gate.spec; }
    @Override protected void onFilterChanged() { if (gate == null) super.onFilterChanged(); else gate.changed(() -> super.onFilterChanged()); }
    @Override public void refreshAll() { if (gate == null) super.refreshAll(); else gate.refresh(() -> super.refreshAll()); }
    @Override protected void updateFilterFooter() { if (gate == null || !gate.restoring) super.updateFilterFooter(); }

    static final class Grouped<T> extends GroupableJpaFilterGrid<T> implements ListForm.GuardedGrid<T> {
        private Gate<T> gate;
        Grouped(Class<T> type, BiFunction<Specification<T>, Pageable, Page<T>> reader, GroupValuesService<T> groups) { super(type, reader, groups); }
        @Override public void guard(Consumer<Runnable> filter, Consumer<Runnable> refresh) {
            gate = new Gate<>(this, this::getFilterEntries, () -> super.buildSpecification(), () -> super.buildFilterTree(),
                () -> super.updateFilterFooter(), filter, refresh);
        }
        @Override public FilterSpecification<T> effective() { return buildSpecification(); }
        @Override public FilterNode filterTree() { return gate == null ? buildFilterTree() : gate.node; }
        @Override protected FilterSpecification<T> buildSpecification() { return gate == null ? super.buildSpecification() : gate.spec; }
        @Override protected void onFilterChanged() { if (gate == null) super.onFilterChanged(); else gate.changed(() -> super.onFilterChanged()); }
        @Override public void refreshAll() { if (gate == null) super.refreshAll(); else gate.refresh(() -> super.refreshAll()); }
        @Override protected void updateFilterFooter() { if (gate == null || !gate.restoring) super.updateFilterFooter(); }
    }

    private static final class Gate<T> {
        final FilterGrid<T> grid;
        final Supplier<List<FilterGrid<T>.FilterEntry>> entries;
        final Supplier<FilterSpecification<T>> rawSpec;
        final Supplier<FilterNode> rawNode;
        final Runnable footer;
        final Consumer<Runnable> filterGuard, refreshGuard;
        Runnable approved;
        FilterSpecification<T> spec;
        FilterNode node;
        boolean restoring;
        Gate(FilterGrid<T> grid, Supplier<List<FilterGrid<T>.FilterEntry>> entries,
                Supplier<FilterSpecification<T>> rawSpec, Supplier<FilterNode> rawNode, Runnable footer,
                Consumer<Runnable> filterGuard, Consumer<Runnable> refreshGuard) {
            this.grid = grid; this.entries = entries; this.rawSpec = rawSpec; this.rawNode = rawNode;
            this.footer = footer; this.filterGuard = filterGuard; this.refreshGuard = refreshGuard;
            approve();
        }
        void approve() { approved = snapshot(); spec = rawSpec.get(); node = rawNode.get(); }
        void changed(Runnable apply) {
            if (restoring) return;
            Runnable proposed = snapshot(); restore(approved);
            filterGuard.accept(() -> { restore(proposed); approve(); apply.run(); footer.run(); });
        }
        void refresh(Runnable apply) {
            if (restoring) return;
            refreshGuard.accept(() -> { approve(); apply.run(); });
        }
        void restore(Runnable state) { restoring = true; try { state.run(); } finally { restoring = false; } }
        Runnable snapshot() {
            List<Runnable> values = new ArrayList<>();
            var savedEntries = List.copyOf(entries.get());
            for (var entry : savedEntries) {
                FieldFilter<? super T> field = entry.filter;
                values.add(() -> grid.addFilter(entry.columnKey, entry.fieldPath, field));
                capture(field.getComponent(), values);
                if (field instanceof TextFilter<?> text) capture(text.getModeSelect(), values);
                if (field instanceof ValueSetFilter<?> set) {
                    boolean includeNull = set.isIncludeNull(); values.add(() -> set.setIncludeNull(includeNull));
                }
            }
            capture(grid.getQuickSearchField(), values);
            FilterNode visual = grid.visualFilter(); values.add(() -> grid.setVisualFilter(visual));
            return () -> {
                Set<String> keys = new HashSet<>(); savedEntries.forEach(e -> keys.add(e.columnKey));
                entries.get().stream().filter(e -> !keys.contains(e.columnKey)).forEach(e -> e.filter.clearValue());
                values.forEach(Runnable::run);
            };
        }
        @SuppressWarnings({"rawtypes", "unchecked"})
        private static void capture(Component component, List<Runnable> result) {
            if (component instanceof HasValue field) {
                Object value = field.getValue();
                Object copy = value instanceof Set<?> set ? new LinkedHashSet<>(set) : value instanceof List<?> list ? new ArrayList<>(list) : value;
                result.add(() -> field.setValue(copy));
            }
            component.getChildren().forEach(child -> capture(child, result));
        }
    }
}
