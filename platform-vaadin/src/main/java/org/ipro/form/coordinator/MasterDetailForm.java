package org.ipro.form.coordinator;

import com.vaadin.flow.component.Composite;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import org.ipro.form.Dirtyable;
import org.ipro.form.FormSaveResult;
import org.ipro.form.Savable;
import org.ipro.form.builtin.ListForm;
import org.ipro.identity.IdentifiableEntity;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/** Editing composition over the ordinary ListForm, with one guarded owner of effective selection. */
public final class MasterDetailForm<T extends IdentifiableEntity<Long>> extends Composite<VerticalLayout> implements Dirtyable, Savable {
    private final ListForm<T, Long> list;
    private final EmbeddedItemHost<T> editor;
    private final Function<Long, Map<String, Object>> copy;
    private final Span notice = new Span();
    private final Button retry = new Button("Повторить обновление списка", event -> retryListRefresh());
    private boolean applying, listRecovery, refreshScheduled, disposed, closePending;
    private T savedSnapshot;
    private Runnable repairList;
    private EmbeddedItemHost.Outcome lastOutcome;

    MasterDetailForm(ListForm<T, Long> list, EmbeddedItemHost<T> editor, Function<Long, Map<String, Object>> copy) {
        this.list = Objects.requireNonNull(list); this.editor = Objects.requireNonNull(editor); this.copy = Objects.requireNonNull(copy);
        getContent().setPadding(false); getContent().setSizeFull(); notice.setVisible(false); retry.setVisible(false);
        var split = new SplitLayout(list, editor); split.setSizeFull(); split.setSplitterPosition(45);
        getContent().add(notice, retry, split); getContent().setFlexGrow(1, split);
        editor.requireTransitionReady(() -> !listRecovery);
        editor.compositionCommands(this::requestClose, this::reconcileSaved);
        editor.addClosedListener(() -> { savedSnapshot = null; inside(() -> list.requestSelection(null)); });
        list.setInteraction(new ListForm.Interaction<>() {
            @Override public void request(ListForm.InteractionKind kind, T target, Runnable approved) { interact(kind, target, approved); }
            @Override public void deleted(T entity) {
                if (editor.entity().map(current -> Objects.equals(current.getId(), entity.getId())).orElse(false)) {
                    editor.clearApproved(); savedSnapshot = null;
                }
                repairList = () -> inside(() -> {
                    if (editor.entity().isPresent()) list.refreshSavedItem(editor.entity().orElseThrow());
                    else { list.requestSelection(null); list.refresh(); }
                });
                try { repairList.run(); }
                catch (RuntimeException failure) { listFailed(); throw failure; }
            }
        });
    }

    public ListForm<T, Long> list() { return list; }
    EmbeddedItemHost<T> editor() { return editor; }
    public java.util.Optional<T> entity() { return editor.entity(); }
    public boolean isTransitionPending() { return closePending || editor.isTransitionPending(); }
    public EmbeddedItemHost.Outcome lastOutcome() { return lastOutcome; }
    public void select(T entity) { list.requestSelection(entity); }
    @Override public boolean isDirty() { return listRecovery || editor.isDirty(); }
    @Override public boolean isReadOnly() { return editor.isReadOnly(); }
    @Override public boolean isRecoveryRequired() { return listRecovery || editor.isRecoveryRequired(); }
    @Override public String getCloseConfirmMessage() { return listRecovery ? "Данные записаны, но список не обновлён." : editor.getCloseConfirmMessage(); }
    public FormSaveResult<T> save() {
        if (listRecovery || closePending) return new FormSaveResult.Failure<>(List.of("Завершите восстановление или текущий переход."), null);
        return editor.save();
    }
    @Override public boolean doSave() { return save().success() && !listRecovery; }

    void saved(T saved) {
        savedSnapshot = saved;
        repairList = () -> inside(() -> list.refreshSavedItem(saved));
        try { repairList.run(); listRecovery = false; retry.setVisible(false); }
        catch (RuntimeException failure) { listFailed(); throw failure; }
        if (!refreshScheduled) getUI().ifPresent(ui -> {
            refreshScheduled = true;
            ui.beforeClientResponse(this, context -> { refreshScheduled = false; reconcileSaved(); });
        });
    }

    /** A UI retry only: never repeats the save or its delivered callback. */
    public void retryListRefresh() {
        if (!listRecovery || repairList == null || editor.isTransitionPending()) return;
        try { repairList.run(); listRecovery = false; retry.setVisible(false); notice.setVisible(false); reconcileSaved(); }
        catch (RuntimeException failure) { listFailed(); show("Данные записаны. Повторное обновление списка не удалось."); }
    }
    private void listFailed() { listRecovery = true; show("Данные записаны. Не удалось обновить список."); retry.setVisible(true); }

    private void interact(ListForm.InteractionKind kind, T target, Runnable approved) {
        if (applying) { approved.run(); return; }
        if (disposed) return;
        if (closePending) { completed(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.BUSY, "Завершите текущий вопрос о закрытии.")); return; }
        if (listRecovery) {
            if (kind == ListForm.InteractionKind.REFRESH) retryListRefresh();
            else completed(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.RECOVERY_REQUIRED, getCloseConfirmMessage()));
            return;
        }
        if (editor.isTransitionPending()) {
            completed(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.BUSY, "Предыдущий запрос ещё не завершён.")); return;
        }
        if (target != null && (kind == ListForm.InteractionKind.SELECT || kind == ListForm.InteractionKind.OPEN || kind == ListForm.InteractionKind.EDIT)
                && editor.entity().map(current -> !Objects.equals(current.getId(), target.getId())).orElse(true)) {
            try {
                if (list.findVisible(target.getId()) == null) {
                    completed(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.NOT_FOUND, "Запись недоступна в текущем списке.")); return;
                }
            } catch (org.springframework.security.access.AccessDeniedException denied) {
                completed(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.DENIED, "Нет доступа к запрошенной записи списка.")); return;
            } catch (RuntimeException failed) {
                completed(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.FAILED, "Не удалось проверить запись в списке.")); return;
            }
        }
        switch (kind) {
            case SELECT, OPEN, EDIT -> {
                Consumer<EmbeddedItemHost.Outcome> after = result -> {
                    if (result.status() == EmbeddedItemHost.Status.OPENED || result.status() == EmbeddedItemHost.Status.CLOSED) inside(approved);
                    completed(result);
                };
                if (target == null) editor.requestClose(after);
                else editor.open(target.getId(), kind == ListForm.InteractionKind.OPEN || list.isReadOnly() ? Map.of("readOnly", true) : null, after);
            }
            case CREATE, COPY -> editor.openPrepared(null,
                () -> kind == ListForm.InteractionKind.COPY ? copy.apply(target.getId()) : Map.of("initialValues", list.getRequiredContextValues()),
                result -> { if (result.status() == EmbeddedItemHost.Status.OPENED) inside(approved); completed(result); });
            default -> editor.guarded(() -> inside(() -> {
                try { approved.run(); reconcile(); savedSnapshot = null; }
                catch (RuntimeException failure) { if (savedSnapshot != null) listFailed(); throw failure; }
            }), this::completed);
        }
    }

    private void reconcile() {
        var entity = editor.entity().orElse(null);
        if (entity == null || entity.getId() == null) return;
        T visible = list.findVisible(entity.getId());
        if (visible == null) editor.clearApproved();
        list.requestSelection(visible);
        list.restoreSelectedPosition();
    }
    private void reconcileSaved() {
        if (disposed || listRecovery || savedSnapshot == null || editor.isDirty() || editor.isTransitionPending()) return;
        var current = editor.entity().orElse(null);
        if (current == null || !Objects.equals(current.getId(), savedSnapshot.getId())) { savedSnapshot = null; return; }
        T snapshot = savedSnapshot;
        editor.guarded(() -> {
            try { inside(this::reconcile); }
            catch (RuntimeException failure) { listFailed(); throw failure; }
        }, result -> {
            if (result.status() == EmbeddedItemHost.Status.OPENED && savedSnapshot == snapshot) savedSnapshot = null;
            completed(result);
        });
    }
    private void inside(Runnable action) { boolean previous = applying; applying = true; try { action.run(); } finally { applying = previous; } }
    private void completed(EmbeddedItemHost.Outcome result) {
        lastOutcome = result;
        if (listRecovery) show("Данные записаны. Не удалось обновить список. Повторите обновление перед продолжением.");
        else if (!result.message().isEmpty()) show(result.message()); else notice.setVisible(false);
    }
    private void show(String message) { notice.setText(message); notice.setVisible(true); }

    public void requestClose(Consumer<EmbeddedItemHost.Outcome> completed) {
        Objects.requireNonNull(completed);
        if (closePending) { completed.accept(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.BUSY, "Предыдущий запрос ещё не завершён.")); return; }
        if (listRecovery) {
            closePending = true;
            var question = new ConfirmDialog(); question.setHeader("Данные уже записаны"); question.setText(getCloseConfirmMessage());
            var answered = new java.util.concurrent.atomic.AtomicBoolean();
            Consumer<Runnable> answer = action -> { if (answered.compareAndSet(false, true)) { question.close(); closePending = false; action.run(); } };
            question.setConfirmButton("Обновить список", e -> answer.accept(() -> {
                retryListRefresh(); completed.accept(new EmbeddedItemHost.Outcome(listRecovery ? EmbeddedItemHost.Status.RECOVERY_REQUIRED : EmbeddedItemHost.Status.CANCELLED, ""));
            }));
            question.setCancelButton("Отмена", e -> answer.accept(() -> completed.accept(new EmbeddedItemHost.Outcome(EmbeddedItemHost.Status.CANCELLED, ""))));
            question.setRejectButton("Закрыть несмотря на ошибку обновления", e -> answer.accept(() -> {
                listRecovery = false;
                editor.requestClose(result -> { if (result.status() != EmbeddedItemHost.Status.CLOSED) listRecovery = true; completed.accept(result); });
            })); question.open(); return;
        }
        editor.requestClose(completed);
    }
    public void beforeClose(Runnable proceed) { requestClose(result -> { if (result.status() == EmbeddedItemHost.Status.CLOSED) proceed.run(); }); }
    public void dispose() { if (closePending) throw new IllegalStateException("Complete close first"); editor.dispose(); disposed = true; }
}
