package org.ipro.form.coordinator;

import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.dom.Element;
import org.ipro.crud.BaseEntity;
import org.ipro.crud.BaseService;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.crud.ServiceLocator;
import org.ipro.events.EventSource;
import org.ipro.form.*;
import org.ipro.form.action.ActionResolver;
import org.ipro.form.action.ReadOnlyReason;
import org.ipro.form.builder.*;
import org.ipro.form.builder.layout.ItemFormLayout;
import org.ipro.form.builder.layout.Layout;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.builtin.ItemTable;
import org.ipro.form.registry.FormResolver;
import org.ipro.metadata.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ItemFormControllerRecoveryTest {
    public static class Document extends BaseEntity { String name = "canonical"; String password; }
    public static class Row extends BaseEntity { }
    static class Card extends ItemForm<Document> {
        final TextField name = new TextField();
        final TextField password = new TextField();
        final External<Document, String, TextField> nameField = external("name", ValueType.of(String.class), () -> name)
            .bind(d -> d.name, (d, v) -> d.name = v);
        final External<Document, String, TextField> secret = external("password", ValueType.of(String.class), () -> password)
            .bind(d -> "", (d, v) -> d.password = v).sensitive();
        final List<FormLifecycle.State<Document>> states = new ArrayList<>();
        final AtomicInteger disposed = new AtomicInteger();
        boolean failState;
        boolean failOpen, preparedReadOnly;
        @Override protected ItemFormLayout layout(Layout l) { return l.of(nameField.element(l), secret.element(l)); }
        @Override protected void behavior(FormBehavior b) {
            lifecycle(b).onPrepare(o -> { preparedReadOnly = o.state().readOnly(); o.own(disposed::incrementAndGet); });
            lifecycle(b).onState(s -> {
                states.add(s);
                if (failOpen && s.reason() == FormLifecycle.Change.OPEN_EXISTING) throw new IllegalStateException("open failed");
                if (failState && s.reason() == FormLifecycle.Change.SAVED) throw new IllegalStateException("state unavailable");
            });
        }
    }
    private UI ui;
    private final MetadataDrivenAggregateSaveService writes = mock(MetadataDrivenAggregateSaveService.class);
    private final ServiceLocator services = mock(ServiceLocator.class);
    @SuppressWarnings("unchecked") private final BaseService<Document, Object> reads = mock(BaseService.class);
    private final ApplicationContext context = mock(ApplicationContext.class);
    private final AtomicInteger notified = new AtomicInteger();

    @BeforeEach void setup() {
        ui = new UI(); UI.setCurrent(ui);
        when(services.<Document, Object>findService(Document.class)).thenReturn(reads);
    }
    @AfterEach void clear() { UI.setCurrent(null); TransactionSynchronizationManager.clear(); }
    private Card card() {
        var form = new Card();
        var metadata = mock(EntityMetadataInfo.class);
        doReturn(Document.class).when(metadata).getEntityClass();
        when(metadata.getFormFields()).thenReturn(List.of());
        form.buildDescription(metadata, mock(FieldFactory.class));
        return form;
    }
    private static Document saved(String name) { var d = new Document(); d.setId(42L); d.setVersion(3L); d.name = name; return d; }
    private MetadataDrivenItemFormSaveAdapter adapter(TableSectionMetadataInfo... descriptors) {
        var registry = mock(SectionMetadataRegistry.class);
        when(registry.forOwner(Document.class)).thenReturn(List.of(descriptors));
        return new MetadataDrivenItemFormSaveAdapter(registry, writes);
    }
    private ItemFormController<Document> controller(Card form) {
        return new ItemFormController<>(form, context, services, d -> notified.incrementAndGet(), () -> { });
    }
    private void saveAnswer(Document saved) {
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI)))
            .thenReturn(new MetadataDrivenAggregateSaveService.AggregateSaveResult<>(saved, List.of()));
    }

    @Test void stateFailureRetainsCommitAndVersionBlocksRetryThenReadsWithoutWriting() {
        var form = card(); form.initializeNewEntity(Map.of()); form.name.setValue("written");
        form.password.setValue("secret draft"); form.failState = true;
        var persisted = saved("written"); saveAnswer(persisted); form.setSaveHandler(adapter()::save);
        var host = controller(form);
        var result = host.save();
        assertThat(result).isInstanceOf(FormSaveResult.CommittedUiFailure.class);
        var failure = (FormSaveResult.CommittedUiFailure<Document>) result;
        assertThat(failure.committed()).isTrue(); assertThat(failure.success()).isFalse();
        assertThat(failure.phase()).isEqualTo(FormSaveResult.Phase.STATE_CALLBACK);
        assertThat(failure.saved().getVersion()).isEqualTo(3L);
        assertThat(form.recoveryRecordId()).isEqualTo(42L); assertThat(form.isDirty()).isTrue();
        assertThat(host.save()).isSameAs(result); assertThat(form.doSave()).isFalse();
        assertThat(adapter().save(form)).isSameAs(result); // Direct adapter callers cannot bypass recovery.
        assertThat(notified).hasValue(0);
        when(reads.findById((Object) 42L)).thenReturn(Optional.empty());
        assertThat(host.recover()).isFalse(); assertThat(form.isRecoveryRequired()).isTrue();
        when(reads.findById((Object) 42L)).thenReturn(Optional.of(saved("read while callback unavailable")));
        assertThat(host.recover()).isFalse(); assertThat(form.isRecoveryRequired()).isTrue(); assertThat(notified).hasValue(0);
        form.password.setValue("input after failure"); form.name.setValue("input after failure");
        form.failState = false; when(reads.findById((Object) 42L)).thenReturn(Optional.of(saved("latest canonical")));
        assertThat(host.recover()).isTrue(); assertThat(form.isRecoveryRequired()).isFalse();
        assertThat(form.name.getValue()).isEqualTo("latest canonical"); assertThat(form.password.isEmpty()).isTrue();
        assertThat(form.isDirty()).isFalse(); assertThat(notified).hasValue(1);
        assertThat(host.save().success()).isTrue(); assertThat(notified).hasValue(1);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test @SuppressWarnings("unchecked")
    void rowApplyFailureDoesNotPublishSavedAndRecoveryReloadsAttachedRows() {
        var form = card(); form.initializeNewEntity(Map.of());
        ItemTable<Row, Document> table = mock(ItemTable.class);
        when(table.getElement()).thenReturn(new Element("div")); when(table.getRowClass()).thenReturn(Row.class);
        when(table.getRows()).thenReturn(List.of()); when(table.validateRows(any())).thenReturn(List.of());
        form.addTableSection("rows", table);
        var descriptor = mock(TableSectionMetadataInfo.class); doReturn(Row.class).when(descriptor).getRowClass();
        var persisted = saved("written");
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI))).thenReturn(
            new MetadataDrivenAggregateSaveService.AggregateSaveResult<>(persisted,
                List.of(new MetadataDrivenAggregateSaveService.SectionResult(Row.class, List.of()))));
        doThrow(new IllegalStateException("row apply failed")).when(table).applyPersistedRows(persisted, List.of());
        form.setSaveHandler(adapter(descriptor)::save); var host = controller(form);
        var result = (FormSaveResult.CommittedUiFailure<Document>) host.save();
        assertThat(result.phase()).isEqualTo(FormSaveResult.Phase.APPLY);
        assertThat(form.states).noneMatch(s -> s.reason() == FormLifecycle.Change.SAVED);
        var canonical = saved("read back"); when(reads.findById((Object) 42L)).thenReturn(Optional.of(canonical));
        assertThat(host.recover()).isTrue(); verify(table).setParent(canonical);
        assertThat(form.states).filteredOn(s -> s.reason() == FormLifecycle.Change.SAVED).hasSize(1);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void notificationFailureStaysSuccessAndIsNeverRedeliveredByCleanSave() {
        var form = card(); form.initializeNewEntity(Map.of()); saveAnswer(saved("persisted"));
        form.setSaveHandler(adapter()::save);
        var title = new AtomicInteger();
        var host = new ItemFormController<>(form, context, services, d -> {
            notified.incrementAndGet(); throw new IllegalStateException("list unavailable after side effect");
        }, () -> { throw new IllegalStateException("link refresh unavailable"); }, title::incrementAndGet);
        assertThat(host.save().success()).isTrue(); assertThat(form.isRecoveryRequired()).isFalse();
        assertThat(host.save().success()).isTrue(); assertThat(notified).hasValue(1); assertThat(title).hasValue(1);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
        form.name.setValue("next edit"); assertThat(host.save().success()).isTrue(); assertThat(notified).hasValue(2);
        verify(writes, times(2)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void writeExceptionPreservesDraftAndDoesNotRequireUiRecovery() {
        var form = card(); form.initializeNewEntity(Map.of()); form.name.setValue("draft"); form.password.setValue("secret");
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI))).thenThrow(new IllegalStateException("commit failed"));
        form.setSaveHandler(adapter()::save);
        var result = controller(form).save();
        assertThat(result).isInstanceOf(FormSaveResult.Failure.class); assertThat(result.committed()).isFalse();
        assertThat(form.isRecoveryRequired()).isFalse(); assertThat(form.name.getValue()).isEqualTo("draft");
        assertThat(form.password.getValue()).isEqualTo("secret"); assertThat(notified).hasValue(0);
    }

    @Test void ambientTransactionIsRejectedBeforeCustomHandlerOrDraftHarvest() {
        var form = card(); form.initializeNewEntity(Map.of()); form.name.setValue("draft");
        var calls = new AtomicInteger(); form.setSaveHandler(f -> { calls.incrementAndGet(); return new FormSaveResult.Success<>(saved("x")); });
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var result = form.save();
        assertThat(result).isInstanceOf(FormSaveResult.Failure.class); assertThat(result.committed()).isFalse();
        assertThat(calls).hasValue(0); assertThat(form.peekEntity().name).isEqualTo("canonical");
    }

    @Test void uncertainCommitCannotBeRetriedOrTurnedIntoConfirmedRecoveryByReading() {
        var form = card(); form.initializeNewEntity(Map.of()); form.name.setValue("draft");
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI)))
            .thenThrow(new org.springframework.transaction.TransactionSystemException("commit confirmation lost"));
        form.setSaveHandler(adapter()::save); var host = controller(form);
        var result = host.save();
        assertThat(result).isInstanceOf(FormSaveResult.Uncertain.class);
        assertThat(result.outcomeKnown()).isFalse(); assertThat(result.committed()).isFalse();
        assertThat(host.save()).isSameAs(result); assertThat(form.doSave()).isFalse();
        assertThat(host.recover()).isFalse(); verifyNoInteractions(reads);
        assertThat(form.name.getValue()).isEqualTo("draft"); assertThat(form.getCloseConfirmMessage()).contains("неизвестен");
        assertThat(host.recoveryQuestion(null).getElement().getProperty("header")).isEqualTo("Исход записи неизвестен");
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void recoveryCloseRequiresExplicitDecisionAndNeverSavesAgain() {
        var form = card(); form.initializeNewEntity(Map.of()); form.failState = true;
        saveAnswer(saved("written")); form.setSaveHandler(adapter()::save); var host = controller(form); host.save();
        var closes = new AtomicInteger(); var question = host.recoveryQuestion(closes::incrementAndGet);
        assertThat(question.getElement().getProperty("header")).isEqualTo("Данные уже записаны");
        ComponentUtil.fireEvent(question, new ConfirmDialog.CancelEvent(question, true)); assertThat(closes).hasValue(0);
        ComponentUtil.fireEvent(question, new ConfirmDialog.RejectEvent(question, true)); assertThat(closes).hasValue(0);
        var again = host.recoveryQuestion(closes::incrementAndGet);
        ComponentUtil.fireEvent(again, new ConfirmDialog.RejectEvent(again, true)); assertThat(closes).hasValue(1);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
        host.dispose(); host.dispose(); assertThat(form.disposed).hasValue(1);
    }

    @Test void finalReadOnlyModePrecedesPrepareAndOpenWithOneCanonicalRead() {
        var form = card(); var resolver = mock(FormResolver.class); var access = mock(ItemFormAccessBinder.class);
        var actions = mock(ActionResolver.class); var canonical = saved("canonical");
        when(reads.findById((Object) 42L)).thenReturn(Optional.of(canonical));
        when(resolver.itemReadPaths(Document.class, "v", null)).thenReturn(List.of());
        when(resolver.resolveItemForm(Document.class, "v", 42L, null)).thenReturn(form);
        when(access.readOnlyReason(actions, canonical)).thenReturn(ReadOnlyReason.typeReadOnly());
        when(context.getBean(FormSaveHandler.class)).thenReturn(mock(FormSaveHandler.class));
        var opened = ItemFormController.open(context, resolver, services, access, actions, actions, Document.class, "v", 42L, null, null);
        assertThat(opened).isSameAs(form); assertThat(form.name.isReadOnly()).isTrue();
        assertThat(form.preparedReadOnly).isTrue();
        assertThat(form.states).singleElement().satisfies(s -> {
            assertThat(s.readOnly()).isTrue(); assertThat(s.reason()).isEqualTo(FormLifecycle.Change.OPEN_EXISTING);
        });
        verify(reads, times(1)).findById((Object) 42L); verify(access).readOnlyReason(actions, canonical);
        assertThat(form.isDirty()).isFalse();
    }

    @Test void unavailablePreflightDoesNotConstructOrPopulateForm() {
        var resolver = mock(FormResolver.class);
        when(resolver.itemReadPaths(Document.class, null, null)).thenReturn(List.of());
        when(reads.findById((Object) 42L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> ItemFormController.open(context, resolver, services, mock(ItemFormAccessBinder.class),
            mock(ActionResolver.class), mock(ActionResolver.class), Document.class, null, 42L, null, null))
            .isInstanceOf(ItemFormWrapperView.RecordUnavailableException.class);
        verify(resolver, never()).resolveItemForm(any(), any(), any(), any());
    }

    @Test void failedOpenDisposesOwnedSubscriptionsOnce() {
        var form = card(); form.failOpen = true;
        var resolver = mock(FormResolver.class); var canonical = saved("canonical");
        when(resolver.resolveItemForm(Document.class, null, 42L, null)).thenReturn(form);
        when(context.getBean(FormSaveHandler.class)).thenReturn(mock(FormSaveHandler.class));
        assertThatThrownBy(() -> ItemFormController.open(context, resolver, services, mock(ItemFormAccessBinder.class),
            mock(ActionResolver.class), mock(ActionResolver.class), Document.class, null, 42L, canonical, null))
            .hasMessage("open failed");
        assertThat(form.disposed).hasValue(1); verifyNoInteractions(reads);
    }
}
