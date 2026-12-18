package org.ipro.form.builder;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.HasValue;
import org.ipro.form.builder.layout.Layout;
import java.util.*;
import java.util.function.*;
import org.ipro.form.builder.FormLifecycle.Access;
import org.ipro.form.builder.FormLifecycle.State;

/** Component-free description owned by one ItemForm instance. */
public final class External<T, V, C extends Component & HasValue<?, V>> {
    final Object owner;
    final String key;
    final ValueType<V> type;
    final Supplier<C> factory;
    Function<T, V> reader;
    BiConsumer<T, V> writer;
    Function<State<T>, Access> access = state -> Access.allow(null);
    Predicate<State<T>> required = state -> false;
    final List<Function<V, String>> validators = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    boolean sensitive;
    private boolean frozen;

    External(Object owner, String key, ValueType<V> type, Supplier<C> factory) {
        this.owner = owner;
        if (key == null || key.isBlank() || key.contains(".")) throw new IllegalArgumentException("External key must be a direct name");
        this.key = key; this.type = Objects.requireNonNull(type); this.factory = Objects.requireNonNull(factory);
    }
    public External<T, V, C> bind(Function<T, V> read, BiConsumer<T, V> write) {
        mutable(); reader = Objects.requireNonNull(read); writer = Objects.requireNonNull(write); return this;
    }
    public External<T, V, C> access(Function<State<T>, Access> policy) {
        mutable(); access = Objects.requireNonNull(policy); return this;
    }
    public External<T, V, C> requiredWhen(Predicate<State<T>> policy) {
        mutable(); required = Objects.requireNonNull(policy); return this;
    }
    public External<T, V, C> validate(Function<V, String> errorOrNull) {
        mutable(); validators.add(Objects.requireNonNull(errorOrNull)); return this;
    }
    public External<T, V, C> sensitive() {
        mutable();
        if (!type.isString()) throw new IllegalArgumentException("Sensitive editor requires a String value");
        sensitive = true; return this;
    }
    public External<T, V, C> readPaths(String... values) {
        mutable(); paths.addAll(List.of(values)); return this;
    }
    public String key() { return key; }
    public List<String> readPaths() { return List.copyOf(paths); }
    public Layout.Element element(Layout layout) { return layout.external(this); }

    void freeze() {
        if (reader == null || writer == null) throw new IllegalArgumentException("External '" + key + "' needs bind(read, write)");
        frozen = true;
    }
    private void mutable() {
        if (frozen) throw new IllegalStateException("External description already compiled: " + key);
    }
}
