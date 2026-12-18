package org.ipro.form.coordinator;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import org.ipro.crud.BaseService;
import org.ipro.crud.ServiceLocator;
import org.ipro.form.FormSaveHandler;
import org.ipro.form.FormSaveResult;
import org.ipro.form.action.ActionResolver;
import org.ipro.form.action.ReadOnlyReason;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.registry.FormResolver;
import org.ipro.identity.IdentifiableEntity;
import org.springframework.context.ApplicationContext;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** One runtime opening, shared by dialog and Workspace. No transaction or persistence engine. */
final class ItemFormController<T extends IdentifiableEntity<Long>> {
    enum Transition { CONTINUE, CANCEL, RECOVERY_REQUIRED }
    static final class OpeningDenied extends RuntimeException {
        OpeningDenied(String reason) { super(reason); }
    }
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ItemFormController.class);
    private final ItemForm<T> form;
    private final ApplicationContext context;
    private final ServiceLocator services;
    private final Consumer<T> savedCallback;
    private final java.util.List<Runnable> refreshChrome;
    private final Button recoveryButton;
    private boolean notified;
    private boolean disposed;

    ItemFormController(ItemForm<T> form, ApplicationContext context, ServiceLocator services,
            Consumer<T> savedCallback, Runnable... refreshChrome) {
        this.form = form;
        this.context = context;
        this.services = services;
        this.savedCallback = savedCallback;
        this.refreshChrome = java.util.List.of(refreshChrome);
        recoveryButton = new Button("Восстановить форму из записанных данных", e -> recoveryQuestion(null).open());
        recoveryButton.setVisible(false);
        form.add(recoveryButton);
    }

    static <T extends IdentifiableEntity<Long>, ID> T readExisting(ServiceLocator services,
            FormResolver resolver, Class<T> type, String variant, ID id, Map<String, Object> parameters) {
        var paths = resolver.itemReadPaths(type, variant, parameters);
        return readCanonical(services, type, id, paths);
    }

    private static <T extends IdentifiableEntity<Long>, ID> T readCanonical(ServiceLocator services,
            Class<T> type, ID id, java.util.Collection<String> paths) {
        BaseService<T, ID> service = services.findService(type);
        return (paths.isEmpty() ? service.findById(id) : service.findById(id, paths)).orElse(null);
    }

    static <T extends IdentifiableEntity<Long>, ID> ItemForm<T> open(ApplicationContext context,
            FormResolver resolver, ServiceLocator services, ItemFormAccessBinder access,
            ActionResolver listActions, ActionResolver itemActions, Class<T> type, String variant,
            ID id, T loaded, Map<String, Object> parameters) {
        if (id == null) {
            String reason = access.blockReasonIfCannotCreate(listActions);
            if (reason != null) throw new OpeningDenied(reason);
        }
        T canonical = id == null ? null : loaded != null ? loaded
            : readExisting(services, resolver, type, variant, id, parameters);
        if (id != null && canonical == null) throw new ItemFormWrapperView.RecordUnavailableException(type, id);
        if (canonical != null && !Objects.equals(id, canonical.getId()))
            throw new IllegalArgumentException("Loaded record does not match the opening id");
        ItemForm<T> form = resolver.resolveItemForm(type, variant, id, parameters);
        try {
            setSaveHandler(context, form);
            ReadOnlyReason reason = canonical == null ? null : access.readOnlyReason(itemActions, canonical);
            if (reason != null) form.setReadOnly(reason);
            else if (FormCoordinator.isReadOnlyRequested(parameters)) form.setReadOnly(ReadOnlyReason.requested());
            // The final mode is already installed when prepare/OPEN observe the entity.
            if (canonical != null) form.setEntity(canonical);
            else {
                Object preset = parameters == null ? null : parameters.get("presetEntity");
                if (preset != null) form.setEntityFactory(() -> type.cast(preset));
                form.initializeNewEntity(FormCoordinator.initialValuesOf(parameters));
                FormCoordinator.seedCopiedRows(form, parameters);
            }
            return form;
        } catch (RuntimeException | Error failure) {
            try { form.disposeOpening(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends IdentifiableEntity<Long>> void setSaveHandler(ApplicationContext context, ItemForm<T> form) {
        form.setSaveHandler((FormSaveHandler<T>) context.getBean(FormSaveHandler.class));
    }

    FormSaveResult<T> save() { return save(null); }

    /** closeFirst preserves the dialog's existing close-before-result contract. */
    FormSaveResult<T> save(Runnable closeFirst) {
        if (disposed) return new FormSaveResult.Failure<>(java.util.List.of("Форма закрыта"), null);
        boolean notify = !notified || form.isDirty();
        FormSaveResult<T> result = form.save();
        if (result instanceof FormSaveResult.Success<T> success) {
            if (closeFirst != null) attempt(closeFirst);
            if (notify) notifySaved(success.saved());
        } else present(result);
        return result;
    }

    private void notifySaved(T saved) {
        // Mark before attempting any side effects; never retry a callback that may have delivered.
        notified = true;
        refreshChrome.forEach(this::attempt);
        if (savedCallback != null) attempt(() -> savedCallback.accept(saved));
        attempt(() -> Notification.show("Сохранено", 2000, Notification.Position.BOTTOM_START)
            .addThemeVariants(NotificationVariant.LUMO_SUCCESS));
    }

    private void attempt(Runnable callback) {
        try { callback.run(); }
        catch (RuntimeException failure) {
            LOG.warn("Card UI notification failed after a completed save", failure);
            try {
                Notification.show("Данные записаны. Не удалось обновить связанный интерфейс.", 5000,
                    Notification.Position.MIDDLE).addThemeVariants(NotificationVariant.LUMO_CONTRAST);
            } catch (RuntimeException unavailable) { LOG.warn("Card warning could not be displayed", unavailable); }
        }
    }

    private void present(FormSaveResult<T> result) {
        if (result instanceof FormSaveResult.Uncertain<T> unknown) {
            recoveryButton.setText("Как проверить результат записи");
            recoveryButton.setVisible(true);
            LOG.warn("Card transaction outcome is uncertain; further writes blocked", unknown.cause());
            Notification.show("Не удалось подтвердить исход записи. Повторная запись заблокирована; проверьте данные отдельно.",
                7000, Notification.Position.MIDDLE).addThemeVariants(NotificationVariant.LUMO_CONTRAST);
        } else if (result instanceof FormSaveResult.CommittedUiFailure<T> failure) {
            recoveryButton.setVisible(true);
            LOG.warn("Committed card requires UI recovery ({})", failure.phase(), failure.cause());
            Notification.show("Данные записаны. Обновление формы не завершено. Перечитайте записанные данные перед продолжением.",
                7000, Notification.Position.MIDDLE).addThemeVariants(NotificationVariant.LUMO_CONTRAST);
        } else if (result instanceof FormSaveResult.Conflict<T> conflict) {
            Notification.show(String.join("\n", conflict.messages()), 5000, Notification.Position.MIDDLE)
                .addThemeVariants(NotificationVariant.LUMO_CONTRAST);
        } else if (result instanceof FormSaveResult.Failure<T> failure) {
            if (AccessDenialPresentation.find(failure.cause()) != null) {
                String title = form.getMetadata() == null ? "карточка" : form.getMetadata().getItemFormTitle();
                AccessDenialPresentation.show(AccessDenialPresentation.describe(failure.cause(),
                    "Не удалось сохранить форму «" + title + "»",
                    context.getBean(org.ipro.metadata.MetadataResolver.class)));
            } else Notification.show(String.join("\n", failure.messages()), 5000, Notification.Position.MIDDLE)
                .addThemeVariants(NotificationVariant.LUMO_ERROR);
        }
    }

    /** No save, including when a previous recovery read/apply failed. */
    boolean recover() {
        if (disposed || !form.isRecoveryRequired()) return false;
        if (form.recoveryRecordId() == null) return false; // No confirmed receipt: a read cannot prove this operation committed.
        try {
            T canonical = readCanonical(services, form.getEntityClass(), form.recoveryRecordId(), form.getReadPaths());
            if (canonical == null)
                throw new ItemFormWrapperView.RecordUnavailableException(form.getEntityClass(), form.recoveryRecordId());
            FormSaveResult<T> result = form.recoverPersistedState(canonical);
            if (result instanceof FormSaveResult.Success<T> success) {
                recoveryButton.setVisible(false);
                notifySaved(success.saved());
                return true;
            }
            present(result);
        } catch (RuntimeException failure) {
            LOG.warn("Canonical card recovery failed; further writes remain blocked", failure);
            Notification.show("Не удалось восстановить форму. Запись уже состоялась; повторная запись заблокирована.",
                7000, Notification.Position.MIDDLE).addThemeVariants(NotificationVariant.LUMO_ERROR);
        }
        return false;
    }

    void beforeClose(Runnable proceed) {
        guard(proceed, ignored -> { }, true);
    }

    /** Embedded transitions receive the asynchronous decision, including cancellation/failure. */
    void requestTransition(Consumer<Transition> completed) {
        guard(() -> completed.accept(Transition.CONTINUE), completed, false);
    }

    private void guard(Runnable proceed, Consumer<Transition> stopped, boolean closeBeforeNotification) {
        if (form.isRecoveryRequired()) recoveryQuestion(proceed, stopped).open();
        else if (!form.isDirty()) proceed.run();
        else {
            ConfirmDialog question = new ConfirmDialog();
            Consumer<Runnable> answer = once(question);
            question.setHeader("Несохранённые изменения");
            question.setText(closeBeforeNotification ? form.getCloseConfirmMessage() : "Есть несохранённые изменения. Записать перед продолжением?");
            if (form.isReadOnly()) question.setConfirmButton(closeBeforeNotification ? "Закрыть" : "Продолжить", e -> answer.accept(proceed));
            else {
                // Save directly: ItemForm.onSave owns the toolbar's physical close,
                // whereas this guard owns exactly this continuation (Workspace included).
                question.setConfirmButton(closeBeforeNotification ? "Сохранить и закрыть" : "Записать и продолжить", e -> answer.accept(() -> {
                    try {
                        FormSaveResult<T> result = closeBeforeNotification ? save(proceed) : save();
                        if (result.success()) { if (!closeBeforeNotification) proceed.run(); }
                        else stopped.accept(form.isRecoveryRequired() ? Transition.RECOVERY_REQUIRED : Transition.CANCEL);
                    } catch (RuntimeException failure) {
                        LOG.warn("Card transition could not complete", failure);
                        stopped.accept(form.isRecoveryRequired() ? Transition.RECOVERY_REQUIRED : Transition.CANCEL);
                    }
                }));
                question.setRejectButton(closeBeforeNotification ? "Закрыть" : "Продолжить без записи", e -> answer.accept(proceed));
            }
            question.setCancelButton("Отмена", e -> answer.accept(() -> stopped.accept(Transition.CANCEL)));
            question.open();
        }
    }

    ConfirmDialog recoveryQuestion(Runnable close) {
        return recoveryQuestion(close, ignored -> { });
    }

    private ConfirmDialog recoveryQuestion(Runnable close, Consumer<Transition> stopped) {
        ConfirmDialog question = new ConfirmDialog();
        Consumer<Runnable> answer = once(question);
        if (form.recoveryRecordId() == null) {
            question.setHeader("Исход записи неизвестен");
            question.setText(form.getCloseConfirmMessage());
            question.setConfirmButton("Остаться", e -> answer.accept(() -> stopped.accept(Transition.RECOVERY_REQUIRED)));
            question.setCancelButton("Отмена", e -> answer.accept(() -> stopped.accept(Transition.RECOVERY_REQUIRED)));
            if (close != null) question.setRejectButton("Закрыть несмотря на неизвестный исход", e -> answer.accept(close));
            return question;
        }
        question.setHeader("Данные уже записаны");
        question.setText("Обновление формы не завершено. Перечитывание заменит поля и строки записанными данными; "
            + "текущий ввод, включая изменения после ошибки, будет потерян. Повторной записи не будет.");
        question.setConfirmButton("Перечитать", e -> answer.accept(() -> stopped.accept(recover() ? Transition.CANCEL : Transition.RECOVERY_REQUIRED)));
        question.setCancelButton("Отмена", e -> answer.accept(() -> stopped.accept(Transition.RECOVERY_REQUIRED)));
        if (close != null) question.setRejectButton("Закрыть несмотря на ошибку обновления", e -> answer.accept(close));
        return question;
    }

    private static Consumer<Runnable> once(ConfirmDialog question) {
        var answered = new java.util.concurrent.atomic.AtomicBoolean();
        return action -> {
            if (answered.compareAndSet(false, true)) { question.close(); action.run(); }
        };
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        try { form.disposeOpening(); }
        catch (RuntimeException failure) { LOG.warn("Card subscription cleanup failed", failure); }
    }
}
