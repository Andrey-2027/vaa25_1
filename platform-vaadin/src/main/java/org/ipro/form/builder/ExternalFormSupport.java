package org.ipro.form.builder;

import com.vaadin.flow.component.*;
import com.vaadin.flow.shared.Registration;
import org.ipro.form.*;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.builder.FormLifecycle.*;
import org.ipro.form.builder.layout.ExternalNode;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.EntityMetadataInfo;
import java.util.*;
import java.util.function.*;

/** Internal per-opening coordinator. Values live only in the existing FormBindingRegistry. */
public final class ExternalFormSupport<T extends IdentifiableEntity<Long>> {
    private final ItemForm<T> form;
    private final FormBindingRegistry registry;
    private final Set<String> declared = new HashSet<>();
    private final Set<External<?, ?, ?>> placed = new LinkedHashSet<>();
    private final List<Consumer<Opening<T>>> prepare = new ArrayList<>();
    private final List<Consumer<State<T>>> states = new ArrayList<>();
    private final List<Registration> subscriptions = new ArrayList<>();
    private boolean active, started, ready, opened, disposed, preview, updatingAccess;
    private Change pending;
    private State<T> current;

    public ExternalFormSupport(ItemForm<T> form, FormBindingRegistry registry) {
        this.form = Objects.requireNonNull(form); this.registry = Objects.requireNonNull(registry);
    }
    public <V, C extends Component & HasValue<?, V>> External<T, V, C> external(String key, ValueType<V> type, Supplier<C> factory) {
        requireNotStarted();
        if (!declared.add(key)) throw error(key, "Duplicate external key");
        active = true;
        try { return new External<>(this, key, type, factory); }
        catch (RuntimeException failure) { throw error(key, failure.getMessage()); }
    }
    public FormLifecycle<T> lifecycle(FormBehavior behavior) {
        requireNotStarted(); active = true;
        return new FormLifecycle<>(this, behavior.isDescriptionFor(form));
    }
    public void beginDescription() { placed.clear(); }
    public void validateAllPlaced() {
        Set<String> placedKeys = new HashSet<>();
        placed.forEach(field -> placedKeys.add(field.key));
        for (String key : new TreeSet<>(declared)) {
            if (!placedKeys.contains(key))
                throw error(key, "External is not placed in layout; add its element(layout) explicitly (remainingFields does not include External)");
        }
    }
    public void validate(External<?, ?, ?> field, EntityMetadataInfo metadata) {
        requireOwned(field);
        if (!placed.add(field)) throw error(field.key, "External placed twice");
        if (metadata.getFieldByName(field.key) != null) throw error(field.key, "External key conflicts with metadata");
        try { field.freeze(); }
        catch (RuntimeException failure) { throw error(field.key, failure.getMessage()); }
    }
    public Component render(ExternalNode node) { return renderTyped(node.field(), node.label()); }
    /** Internal renderer callback for editors without native FormItem required synchronization. */
    public void requiredIndicator(ExternalNode node, Consumer<Boolean> indicator) {
        binding(node.field()).requiredIndicator = Objects.requireNonNull(indicator);
    }
    private <E, V, C extends Component & HasValue<?, V>> Component renderTyped(External<E, V, C> field, String label) {
        requireOwned(field);
        C editor = Objects.requireNonNull(field.factory.get(), "External editor factory result: " + field.key);
        if (editor.getParent().isPresent() || editor.isAttached()) throw error(field.key, "Editor already belongs to a component tree");
        field.type.checked(editor.getEmptyValue());
        field.type.checked(editor.getValue());
        if (editor instanceof HasLabel labelled && label != null) labelled.setLabel(label);
        String actualLabel = label != null ? label : editor instanceof HasLabel labelled ? labelled.getLabel() : field.key;
        if (actualLabel == null || actualLabel.isBlank()) actualLabel = field.key;
        registry.add(new ExternalBinding<>(field, editor, actualLabel));
        return editor;
    }
    void addPrepare(Consumer<Opening<T>> callback) { requireNotStarted(); prepare.add(callback); }
    void addState(Consumer<State<T>> callback) { requireNotStarted(); states.add(callback); }
    <V, C extends Component & HasValue<?, V>> void onChange(External<T, V, C> field, Consumer<V> callback, boolean description) {
        requirePlaced(field);
        if (!description && !preview) subscriptions.add(form.listenToFieldChanges(field.key, event -> {
            if (!disposed && (event.source() == ValueChangeSource.USER || event.source() == ValueChangeSource.HANDLER))
                callback.accept(field.type.checked(event.value()));
        }));
    }
    public void preview() { requireNotStarted(); preview = true; active = true; }
    public boolean isPreview() { return preview; }
    public boolean isActive() { return active; }
    public void checkCanOpen() { if (active) requireNotStarted(); }

    /** Called with an installed canonical entity, while ItemForm suppresses load events. */
    public void beginOpening(T entity) {
        if (!active) return;
        requireNotStarted(); started = true;
        pending = entity.getId() == null ? Change.OPEN_NEW : Change.OPEN_EXISTING;
        current = state(entity, pending);
        if (preview) return;
        var opening = new Opening<T>() {
            @Override public State<T> state() { return current; }
            @Override public <V, C extends Component & HasValue<?, V>> C editor(External<T, V, C> field) {
                requirePreparing();
                @SuppressWarnings("unchecked") C editor = (C) binding(field).getComponent();
                return editor;
            }
            @Override public <V, C extends Component & HasValue<?, V>> void restrict(External<T, V, C> field, Access access) {
                requirePreparing(); binding(field).preparation = Objects.requireNonNull(access);
            }
            @Override public void own(Registration subscription) {
                requirePreparing(); subscriptions.add(Objects.requireNonNull(subscription));
            }
            private void requirePreparing() {
                if (ready || disposed || pending == null) throw new IllegalStateException("Opening preparation has ended");
            }
        };
        try { for (var callback : List.copyOf(prepare)) callback.accept(opening); }
        catch (RuntimeException | Error failure) {
            failedApplication(failure);
            throw failure;
        }
    }
    public void saved(T saved) {
        if (!active) return;
        if (!started || disposed) throw new IllegalStateException("No live opening to apply saved state: " + form.getClass().getName());
        Objects.requireNonNull(saved, "saved entity");
        T previous = form.peekEntity();
        if (previous != null && previous.getId() != null && !previous.getId().equals(saved.getId()))
            throw new IllegalArgumentException("Saved state belongs to another record: " + form.getClass().getName());
        pending = Change.SAVED;
    }
    public void completeLoad() {
        if (!active || disposed || pending == null) return;
        Change reason = pending;
        current = state(form.peekEntity(), reason);
        refreshPolicies(current);
        registry.markClean();
        pending = null; ready = true;
        if (!preview) for (var callback : List.copyOf(states)) callback.accept(current);
        opened = true;
    }
    /** Re-evaluate the operation owner explicitly, without re-reading values/providers. */
    public void refreshAccess() {
        if (!ready || disposed || updatingAccess || form.isLoadingValues()) return;
        updatingAccess = true;
        try {
            current = state(form.peekEntity(), Change.ACCESS_CHANGED);
            refreshPolicies(current);
            if (!preview) for (var callback : List.copyOf(states)) callback.accept(current);
        } finally { updatingAccess = false; }
    }
    private State<T> state(T entity, Change reason) {
        return new State<>(Objects.requireNonNull(entity), entity.getId() == null, preview || form.readOnlyReason() != null, reason);
    }
    private void refreshPolicies(State<T> state) {
        for (var field : placed) binding(field).policies(state);
    }
    public void failedApplication() { pending = null; ready = false; }
    public void failedApplication(Throwable failure) {
        failedApplication();
        if (!opened && started) {
            try { dispose(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
        }
    }
    public void dispose() {
        if (disposed) return;
        disposed = true; ready = false; pending = null;
        RuntimeException failure = null;
        for (Registration subscription : List.copyOf(subscriptions)) {
            try { subscription.remove(); }
            catch (RuntimeException problem) { if (failure == null) failure = problem; else failure.addSuppressed(problem); }
        }
        subscriptions.clear(); prepare.clear(); states.clear();
        if (failure != null) throw failure;
    }
    private void requireNotStarted() {
        if (started || disposed) throw new IllegalStateException("One ItemForm instance supports one opening: " + form.getClass().getName());
    }
    private void requireOwned(External<?, ?, ?> field) {
        if (Objects.requireNonNull(field).owner != this) throw error(field.key, "External belongs to another form");
    }
    private void requirePlaced(External<?, ?, ?> field) {
        requireOwned(field);
        if (!placed.contains(field)) throw error(field.key, "External is not placed in layout");
    }
    @SuppressWarnings("unchecked")
    private ExternalBinding<?, ?, ?> binding(External<?, ?, ?> field) {
        requirePlaced(field);
        return (ExternalBinding<?, ?, ?>) registry.getBinding(field.key).orElseThrow();
    }
    private IllegalArgumentException error(String key, String message) {
        return new IllegalArgumentException("Form " + form.getClass().getName() + ", external '" + key + "': " + message);
    }

    private final class ExternalBinding<E, V, C extends Component & HasValue<?, V>> extends FormBinding {
        private final External<E, V, C> field;
        private final C editor;
        private Object baseline;
        private Access preparation = Access.allow(null);
        private boolean required;
        private Consumer<Boolean> requiredIndicator = ignored -> { };
        ExternalBinding(External<E, V, C> field, C editor, String label) {
            super(new BindingDescriptor(field.key, label, false), null, editor,
                entity -> field.reader.apply(castEntity(entity)),
                (entity, value) -> field.writer.accept(castEntity(entity), field.type.checked(value)),
                editor::getValue, value -> editor.setValue(field.type.checked(value)),
                value -> Objects.equals(value, editor.getEmptyValue()), editor::setReadOnly);
            this.field = field; this.editor = editor;
            // Until canonical load + access evaluation, no programmatic write may escape.
            setLocked(true);
        }
        @SuppressWarnings("unchecked") private static <E> E castEntity(Object entity) { return (E) entity; }
        void policies(State<T> state) {
            @SuppressWarnings("unchecked") State<E> typed = (State<E>) state;
            Access owner = preview ? Access.allow(null) : Objects.requireNonNull(field.access.apply(typed), "External access decision");
            required = !preview && field.required.test(typed);
            editor.setRequiredIndicatorVisible(required);
            requiredIndicator.accept(required);
            editor.getParent().filter(com.vaadin.flow.component.formlayout.FormLayout.FormItem.class::isInstance).ifPresent(item -> {
                item.getElement().setAttribute("required", required);
                // Native Vaadin editors synchronize required/ARIA via FormItem's observer.
                // A bare HasValue has no native ARIA synchronization; FormItem owns its indicator.
                if (!(editor instanceof HasLabel)) {
                    editor.getElement().setAttribute("aria-required", Boolean.toString(required));
                }
            });
            setLocked(!owner.allowed() || !preparation.allowed() || disposed || preview);
            setReadOnly(state.readOnly());
            if (editor instanceof HasHelper helper) helper.setHelperText(
                Objects.requireNonNullElse(!preparation.allowed() ? preparation.message() : owner.message(), ""));
        }
        @Override public void applyToEntity(Object entity) {
            if (!ready || disposed || isReadOnly()) return;
            field.writer.accept(castEntity(entity), field.type.copy(editor.getValue()));
        }
        @Override public void readFromEntity(Object entity) {
            V value = field.type.copy(field.reader.apply(castEntity(entity)));
            if (field.sensitive && value != null && !Objects.equals(value, editor.getEmptyValue()))
                throw error(field.key, "Sensitive reader must return an empty value");
            setValue(value);
            markClean();
        }
        @Override public void markClean() {
            if (field.sensitive) { baseline = null; return; }
            baseline = field.type.snapshot(editor.getValue());
        }
        @Override public boolean isDirty() {
            return field.sensitive ? !editor.isEmpty() : !Objects.equals(field.type.snapshot(editor.getValue()), baseline);
        }
        @Override public boolean isValid() { return getValidationError() == null; }
        @Override public String getValidationError() {
            if (isReadOnly()) return null;
            V value = field.type.checked(editor.getValue());
            String message = null;
            boolean requiredError = required && editor.isEmpty();
            if (requiredError) message = "обязательно для заполнения";
            if (message == null) for (var validator : field.validators) {
                message = validator.apply(value);
                if (message != null) break;
            }
            if (editor instanceof HasValidation validation) {
                // Component parsing errors are independent from our required/custom rules.
                boolean ruleError = message != null;
                if (message == null && validation.isInvalid() && !ownValidation)
                    message = Objects.requireNonNullElse(validation.getErrorMessage(), "некорректное значение");
                ownValidation = ruleError;
                validation.setInvalid(message != null);
                validation.setErrorMessage(message == null ? "" : field.sensitive && !requiredError ? "некорректное значение" : message);
            }
            return message == null ? null : getDescriptor().label() + ": " + (field.sensitive && !requiredError ? "некорректное значение" : message);
        }
        private boolean ownValidation;
    }
}
