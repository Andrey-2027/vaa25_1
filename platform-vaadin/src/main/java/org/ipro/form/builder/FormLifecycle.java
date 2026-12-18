package org.ipro.form.builder;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.HasValue;
import com.vaadin.flow.shared.Registration;
import java.util.Objects;
import java.util.function.Consumer;

/** Typed behavior of one opening; declaration never executes application callbacks. */
public final class FormLifecycle<T extends org.ipro.identity.IdentifiableEntity<Long>> {
    public enum Change { OPEN_NEW, OPEN_EXISTING, SAVED, ACCESS_CHANGED }
    public record State<T>(T entity, boolean isNew, boolean readOnly, Change reason) { }
    public record Access(boolean allowed, String message) {
        public static Access allow(String helper) { return new Access(true, helper); }
        public static Access deny(String reason) { return new Access(false, reason); }
    }
    public interface Opening<T> {
        State<T> state();
        <V, C extends Component & HasValue<?, V>> C editor(External<T, V, C> field);
        <V, C extends Component & HasValue<?, V>> void restrict(External<T, V, C> field, Access restriction);
        /** The opening owns this subscription. Detach/reattach does not remove it. */
        void own(Registration subscription);
    }

    private final ExternalFormSupport<T> support;
    private final boolean description;
    FormLifecycle(ExternalFormSupport<T> support, boolean description) {
        this.support = support; this.description = description;
    }
    public void onPrepare(Consumer<Opening<T>> callback) {
        Objects.requireNonNull(callback);
        if (!description) support.addPrepare(callback);
    }
    public void onState(Consumer<State<T>> callback) {
        Objects.requireNonNull(callback);
        if (!description) support.addState(callback);
    }
    public <V, C extends Component & HasValue<?, V>> void onChange(External<T, V, C> field, Consumer<V> callback) {
        Objects.requireNonNull(callback);
        support.onChange(field, callback, description);
    }
}
