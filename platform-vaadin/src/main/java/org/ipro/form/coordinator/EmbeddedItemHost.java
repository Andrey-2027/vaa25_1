package org.ipro.form.coordinator;

import com.vaadin.flow.component.Composite;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.shared.Registration;
import org.ipro.crud.ServiceLocator;
import org.ipro.form.CommandBar;
import org.ipro.form.Dirtyable;
import org.ipro.form.FormSaveResult;
import org.ipro.form.Savable;
import org.ipro.form.action.ActionResolvers;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.link.EntityStructureNavigation;
import org.ipro.form.link.FormLinkService;
import org.ipro.form.registry.FormResolver;
import org.ipro.identity.IdentifiableEntity;
import org.springframework.context.ApplicationContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * An owned, reusable embedded editor slot, created by {@link FormNavigator}.
 * Open/close are asynchronous guarded requests. The current editor survives cancellation
 * and failed target construction. Detach never disposes the opening.
 *
 * <p>One request is pending at a time (first target wins; later requests receive BUSY).
 * A successful recovery cancels the pending transition: request it again explicitly.
 * Owner teardown is {@code requestClose(result -> { if (result.status() == Status.CLOSED)
 * host.dispose(); })}; dispose refuses an occupied slot or a pending operation.</p>
 */
public final class EmbeddedItemHost<T extends IdentifiableEntity<Long>> extends Composite<VerticalLayout>
        implements Dirtyable, Savable {
    public enum Status { OPENED, CLOSED, CANCELLED, RECOVERY_REQUIRED, BUSY, NOT_FOUND, DENIED, FAILED }
    public record Outcome(Status status, String message) {
        public Outcome { Objects.requireNonNull(status); Objects.requireNonNull(message); }
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(EmbeddedItemHost.class);
    private final Class<T> type;
    private final String variant;
    private final Consumer<T> onSaved;
    private final ApplicationContext context;
    private final FormResolver resolver;
    private final ServiceLocator services;
    private final ItemFormAccessBinder access;
    private final ActionResolvers actions;
    private final FormLinkService links;
    private final EntityStructureNavigation structure;
    private final Span notice = new Span();
    private final List<Runnable> closedListeners = new ArrayList<>();
    private ItemForm<T> form;
    private ItemFormController<T> controller;
    private Map<String, Object> parameters = Map.of();
    private long sequence;
    private Long pending;
    private boolean saving, notifying, disposed;
    private boolean guardedAction;
    private java.util.function.BooleanSupplier transitionReady = () -> true;
    private Consumer<Consumer<Outcome>> closeCommand = this::requestClose;
    private Runnable afterSave = () -> { };
    private String title = "";

    EmbeddedItemHost(Class<T> type, String variant, Consumer<T> onSaved, ApplicationContext context,
            FormResolver resolver, ServiceLocator services, ItemFormAccessBinder access,
            ActionResolvers actions, FormLinkService links, EntityStructureNavigation structure) {
        this.type = Objects.requireNonNull(type);
        this.variant = variant;
        this.onSaved = onSaved;
        this.context = context;
        this.resolver = resolver;
        this.services = services;
        this.access = access;
        this.actions = actions;
        this.links = links;
        this.structure = structure;
        getContent().addClassName("ipro-item-host");
        getContent().setPadding(false); getContent().setSpacing(false); getContent().setSizeFull();
        notice.setVisible(false); getContent().add(notice);
    }

    /** Null id creates a new entity. Parameters use the same adapter as dialog/Workspace. */
    public void open(Long id, Map<String, Object> parameters, Consumer<Outcome> completed) {
        Objects.requireNonNull(completed, "completed");
        if (!available(completed)) return;
        Map<String, Object> snapshot = parameters == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
        if (id != null && form != null && !form.isRecoveryRequired() && id.equals(form.peekEntity().getId())
                && this.parameters.equals(snapshot)) { deliver(completed, outcome(Status.OPENED, "")); return; }
        openPrepared(id, () -> snapshot, completed);
    }

    void openPrepared(Long id, java.util.function.Supplier<Map<String, Object>> prepare, Consumer<Outcome> completed) {
        Objects.requireNonNull(completed, "completed");
        if (!available(completed)) return;
        // Preparation of copied data belongs after consent, not at the toolbar click.
        long token = ++sequence; pending = token;
        transition(token, decision -> {
            if (decision != ItemFormController.Transition.CONTINUE) {
                finish(token, completed, stopped(decision));
                return;
            }
            Map<String, Object> values = prepare == null ? null : prepare.get();
            install(token, id, values == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(values)), completed);
        }, completed);
    }

    void requireTransitionReady(java.util.function.BooleanSupplier ready) { transitionReady = Objects.requireNonNull(ready); }
    void compositionCommands(Consumer<Consumer<Outcome>> close, Runnable saved) {
        closeCommand = Objects.requireNonNull(close); afterSave = Objects.requireNonNull(saved);
    }

    /** Platform composition continuation: approve a list operation without destroying the editor. */
    void guarded(Runnable action, Consumer<Outcome> completed) {
        if (!available(completed)) return;
        long token = ++sequence; pending = token;
        transition(token, decision -> {
            if (decision != ItemFormController.Transition.CONTINUE) { finish(token, completed, stopped(decision)); return; }
            guardedAction = true;
            try { action.run(); }
            finally { guardedAction = false; }
            finish(token, completed, outcome(Status.OPENED, ""));
        }, completed);
    }

    void clearApproved() {
        if (!guardedAction) throw new IllegalStateException("No approved composition transition");
        clear();
    }

    public void open(Long id, Consumer<Outcome> completed) { open(id, null, completed); }

    /** Clears this slot only after consent. It remains reusable until dispose(). */
    public void requestClose(Consumer<Outcome> completed) {
        Objects.requireNonNull(completed, "completed");
        if (!available(completed)) return;
        long token = ++sequence; pending = token;
        transition(token, decision -> {
            if (decision != ItemFormController.Transition.CONTINUE) {
                finish(token, completed, stopped(decision));
                return;
            }
            boolean occupied = form != null;
            clear();
            if (!current(token)) return;
            pending = null;
            notifying = true;
            try {
                if (occupied) for (Runnable listener : List.copyOf(closedListeners)) attempt(listener);
            } finally { notifying = false; }
            deliver(completed, outcome(Status.CLOSED, ""));
        }, completed);
    }

    /** Host removal uses the same asynchronous protocol as replacement. */
    public void beforeClose(Runnable proceed) {
        Objects.requireNonNull(proceed);
        requestClose(result -> { if (result.status() == Status.CLOSED) proceed.run(); });
    }

    /** Explicit final owner teardown; never a way to silently discard a live editor. */
    public void dispose() {
        if (disposed) return;
        if (form != null || pending != null || saving) throw new IllegalStateException("Request and complete close before disposing EmbeddedItemHost");
        disposed = true; closedListeners.clear();
    }

    /** Fires before request completion; teardown is allowed, reentrant open receives BUSY. */
    public Registration addClosedListener(Runnable listener) {
        Objects.requireNonNull(listener);
        if (disposed) throw new IllegalStateException("EmbeddedItemHost is disposed");
        closedListeners.add(listener);
        var removed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> { if (removed.compareAndSet(false, true)) closedListeners.remove(listener); };
    }

    /** Canonical entity reference, without applying the current editor draft. */
    public Optional<T> entity() { return form == null ? Optional.empty() : Optional.ofNullable(form.peekEntity()); }
    public String title() { return title; }
    public boolean isOpened() { return form != null; }
    public boolean isTransitionPending() { return pending != null; }
    @Override public boolean isDirty() { return form != null && form.isDirty(); }
    @Override public boolean isReadOnly() { return form != null && form.isReadOnly(); }
    @Override public boolean isRecoveryRequired() { return form != null && form.isRecoveryRequired(); }
    @Override public String getCloseConfirmMessage() { return form == null ? "" : form.getCloseConfirmMessage(); }

    /** Save without leaving the slot; result has the same meaning as dialog/Workspace. */
    public FormSaveResult<T> save() {
        if (disposed || controller == null) return failure("Карточка не открыта.");
        if (busy()) return failure("Предыдущая операция ещё не завершена.");
        if (!transitionReady.getAsBoolean()) return failure("Данные записаны. Обновите список перед продолжением.");
        saving = true;
        FormSaveResult<T> result;
        try { result = controller.save(); }
        finally { saving = false; }
        if (result.success()) afterSave.run();
        return result;
    }
    @Override public boolean doSave() { return save().success(); }

    private boolean busy() { return pending != null || saving || notifying; }
    private boolean available(Consumer<Outcome> completed) {
        if (disposed) { deliver(completed, outcome(Status.FAILED, "Встроенная карточка освобождена.")); return false; }
        if (busy()) { deliver(completed, outcome(Status.BUSY, "Предыдущий запрос ещё не завершён.")); return false; }
        return true;
    }
    private boolean current(long token) { return pending != null && pending == token; }
    private void transition(long token, Consumer<ItemFormController.Transition> completion, Consumer<Outcome> completed) {
        if (!transitionReady.getAsBoolean()) {
            finish(token, completed, outcome(Status.RECOVERY_REQUIRED, "Данные записаны. Обновите список перед продолжением.")); return;
        }
        Consumer<ItemFormController.Transition> guarded = decision -> {
            if (!current(token)) return;
            if (decision == ItemFormController.Transition.CONTINUE && !transitionReady.getAsBoolean()) {
                finish(token, completed, outcome(Status.RECOVERY_REQUIRED, "Данные записаны. Обновите список перед продолжением."));
                return;
            }
            try { completion.accept(decision); }
            catch (RuntimeException failure) { failedTransition(token, completed, failure); }
        };
        try {
            if (controller == null) guarded.accept(ItemFormController.Transition.CONTINUE);
            else controller.requestTransition(guarded);
        } catch (RuntimeException failure) {
            failedTransition(token, completed, failure);
        }
    }

    private void failedTransition(long token, Consumer<Outcome> completed, RuntimeException failure) {
        if (!current(token)) return;
        LOG.warn("Embedded transition could not complete", failure);
        if (form != null && form.getParent().isEmpty()) {
            try { getContent().add(form); }
            catch (RuntimeException restoreFailure) { LOG.warn("Previous embedded editor could not reattach", restoreFailure); }
        }
        finishFailure(token, completed, isRecoveryRequired() ? Status.RECOVERY_REQUIRED : Status.FAILED,
            isRecoveryRequired() ? getCloseConfirmMessage() : "Не удалось завершить переход.");
    }

    private void install(long token, Long id, Map<String, Object> parameters, Consumer<Outcome> completed) {
        ItemForm<T> candidate = null;
        ItemFormController<T> candidateController = null;
        boolean installed = false;
        Outcome rejection = null;
        try {
            candidate = ItemFormController.open(context, resolver, services, access,
                actions.list(type, variant), actions.item(type, variant), type, variant, id, null, parameters);
            final ItemForm<T> target = candidate;
            Runnable refreshLink = ItemFormLinkAffordance.attach(target, links, actions.item(type, variant), type, variant);
            candidateController = new ItemFormController<>(target, context, services, this::saved,
                refreshLink, () -> { if (form == target) title = ItemFormWrapperView.titleFor(context, target, variant); });
            target.setPadding(false);
            target.setHeightFull();
            org.ipro.form.FormDock.findOn(target).ifPresent(
                dock -> dock.setHeightMode(org.ipro.form.FormDock.HeightMode.FILL));
            target.setOnWrite(this::save);
            target.setOnSave(() -> { if (save().success()) closeCommand.accept(ignored -> { }); });
            target.setOnCancel(() -> closeCommand.accept(ignored -> { }));
            target.withCloseCommand(); target.withDefaultCommands();
            FormStructureAffordance.attach(CommandBar.forForm(target), type, structure, false);
            String newTitle = ItemFormWrapperView.titleFor(context, target, variant);
            getContent().setFlexGrow(1, target);
            // Attach the fully populated candidate before releasing the old opening.
            getContent().add(target);
            notice.setVisible(false);
            if (form != null) getContent().remove(form);
            ItemFormController<T> previous = controller;
            form = target; controller = candidateController; this.parameters = parameters; title = newTitle;
            installed = true;
            if (previous != null) previous.dispose();
            finish(token, completed, outcome(Status.OPENED, ""));
        } catch (ItemFormWrapperView.RecordUnavailableException unavailable) {
            rejection = outcome(Status.NOT_FOUND, "Запись недоступна или удалена.");
        } catch (ItemFormController.OpeningDenied denied) {
            rejection = outcome(Status.DENIED, denied.getMessage());
        } catch (RuntimeException failure) {
            LOG.warn("Embedded card could not open {}", type.getName(), failure);
            if (AccessDenialPresentation.find(failure) != null)
                rejection = outcome(Status.DENIED, "Недостаточно прав для открытия карточки.");
            else rejection = outcome(Status.FAILED, "Не удалось открыть карточку.");
        } finally {
            if (!installed && candidate != null) {
                getContent().remove(candidate);
                if (candidateController != null) candidateController.dispose();
                else try { candidate.disposeOpening(); } catch (RuntimeException cleanup) { LOG.warn("Failed opening cleanup", cleanup); }
                if (form != null && form.getParent().isEmpty()) getContent().add(form);
            }
        }
        if (rejection != null) finishFailure(token, completed, rejection.status(), rejection.message());
    }

    private void clear() {
        if (form != null) getContent().remove(form);
        if (controller != null) controller.dispose();
        form = null; controller = null; title = ""; parameters = Map.of(); notice.setVisible(false);
    }
    private void saved(T saved) {
        if (onSaved == null) return;
        notifying = true;
        try { onSaved.accept(saved); }
        finally { notifying = false; }
    }
    private Outcome stopped(ItemFormController.Transition decision) {
        return decision == ItemFormController.Transition.RECOVERY_REQUIRED
            ? outcome(Status.RECOVERY_REQUIRED, getCloseConfirmMessage())
            : outcome(Status.CANCELLED, "Переход отменён.");
    }
    private void finishFailure(long token, Consumer<Outcome> completed, Status status, String message) {
        if (!current(token)) return;
        notice.setText(message); notice.setVisible(true);
        finish(token, completed, outcome(status, message));
    }
    private void finish(long token, Consumer<Outcome> completed, Outcome result) {
        if (!current(token)) return;
        pending = null;
        deliver(completed, result);
    }
    private static Outcome outcome(Status status, String message) { return new Outcome(status, message); }
    private FormSaveResult<T> failure(String message) {
        notice.setText(message); notice.setVisible(true);
        return new FormSaveResult.Failure<>(List.of(message), null);
    }
    private void deliver(Consumer<Outcome> completed, Outcome result) { attempt(() -> completed.accept(result)); }
    private void attempt(Runnable callback) {
        try { callback.run(); }
        catch (RuntimeException failure) { LOG.warn("Embedded host notification failed", failure); }
    }
}
