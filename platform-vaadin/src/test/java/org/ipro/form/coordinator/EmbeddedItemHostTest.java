package org.ipro.form.coordinator;

import com.vaadin.flow.component.ComponentEvent;
import com.vaadin.flow.component.ComponentEventListener;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.dom.Element;
import org.ipro.crud.BaseService;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.crud.ServiceLocator;
import org.ipro.events.EventSource;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormSaveHandler;
import org.ipro.form.FormSaveResult;
import org.ipro.form.MetadataDrivenItemFormSaveAdapter;
import org.ipro.form.action.*;
import org.ipro.form.builtin.ItemTable;
import org.ipro.form.link.FormLinkService;
import org.ipro.form.registry.FormResolver;
import org.ipro.metadata.EntityMetadataInfo;
import org.ipro.metadata.SectionMetadataRegistry;
import org.ipro.metadata.TableSectionMetadataInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.springframework.context.ApplicationContext;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.ipro.form.coordinator.EmbeddedItemHost.Status.*;
import org.ipro.form.coordinator.ItemFormControllerRecoveryTest.Card;
import org.ipro.form.coordinator.ItemFormControllerRecoveryTest.Document;
import org.ipro.form.coordinator.ItemFormControllerRecoveryTest.Row;

class EmbeddedItemHostTest {
    private UI ui;
    private final ApplicationContext context = mock(ApplicationContext.class);
    private final FormResolver resolver = mock(FormResolver.class);
    private final ServiceLocator services = mock(ServiceLocator.class);
    @SuppressWarnings("unchecked") private final BaseService<Document, Object> reads = mock(BaseService.class);
    private final MetadataDrivenAggregateSaveService writes = mock(MetadataDrivenAggregateSaveService.class);
    private final SectionMetadataRegistry sections = mock(SectionMetadataRegistry.class);
    private final ItemFormAccessBinder access = mock(ItemFormAccessBinder.class);
    private final ActionResolvers actions = mock(ActionResolvers.class);
    private final List<Card> built = new ArrayList<>();
    private final Queue<Card> supplied = new ArrayDeque<>();
    private final Map<Long, Document> records = new HashMap<>();
    private final AtomicInteger notifications = new AtomicInteger();
    private Consumer<Document> saved = d -> { };

    @BeforeEach void setup() {
        ui = new UI(); UI.setCurrent(ui);
        var session = mock(com.vaadin.flow.server.VaadinSession.class, RETURNS_DEEP_STUBS);
        when(session.hasLock()).thenReturn(true); when(session.getErrorHandler()).thenReturn(null);
        ui.getInternals().setSession(session);
        when(services.<Document, Object>findService(Document.class)).thenReturn(reads);
        when(reads.findById(any(Object.class))).thenAnswer(a -> Optional.ofNullable(records.get(a.getArgument(0))));
        when(resolver.itemReadPaths(eq(Document.class), eq("v"), anyMap())).thenReturn(List.of());
        when(resolver.resolveItemForm(eq(Document.class), eq("v"), any(), anyMap())).thenAnswer(a -> {
            Card card = supplied.isEmpty() ? card() : supplied.remove(); built.add(card); return card;
        });
        var action = mock(ActionResolver.class);
        when(action.decide(any(CrudAction.class), any(), anyBoolean())).thenReturn(ActionDecision.hidden(ActionDecision.Reason.NOT_LINKABLE, "no route"));
        when(actions.item(Document.class, "v")).thenReturn(action);
        when(actions.list(Document.class, "v")).thenReturn(action);
        when(sections.forOwner(Document.class)).thenReturn(List.of());
        var adapter = new MetadataDrivenItemFormSaveAdapter(sections, writes);
        FormSaveHandler<Document> handler = adapter::save;
        when(context.getBean(FormSaveHandler.class)).thenReturn(handler);
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI))).thenAnswer(a -> {
            Document input = a.getArgument(0); Document persisted = record(input.getId() == null ? 42L : input.getId(), input.name);
            persisted.setVersion(input.getVersion() == null ? 0L : input.getVersion() + 1);
            records.put(persisted.getId(), persisted);
            return new MetadataDrivenAggregateSaveService.AggregateSaveResult<>(persisted, List.of());
        });
    }
    @AfterEach void clear() { UI.setCurrent(null); }
    private Card card() {
        var card = new Card(); var metadata = mock(EntityMetadataInfo.class);
        doReturn(Document.class).when(metadata).getEntityClass(); when(metadata.getFormFields()).thenReturn(List.of());
        when(metadata.getItemFormTitle()).thenReturn("Card"); card.buildDescription(metadata, mock(FieldFactory.class)); return card;
    }
    private EmbeddedItemHost<Document> host() {
        return new EmbeddedItemHost<>(Document.class, "v", d -> { notifications.incrementAndGet(); saved.accept(d); },
            context, resolver, services, access, actions, mock(FormLinkService.class), null);
    }
    private static Document record(long id, String name) { var d = new Document(); d.setId(id); d.setVersion(1L); d.name = name; return d; }
    private static EmbeddedItemHost.Outcome open(EmbeddedItemHost<Document> host, Long id) {
        var results = new ArrayList<EmbeddedItemHost.Outcome>(); host.open(id, results::add); return results.getFirst();
    }
    private Card current() { return built.getLast(); }
    private static ConfirmDialog question(MockedConstruction<ConfirmDialog> dialogs) { return dialogs.constructed().getLast(); }
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void answer(ConfirmDialog dialog, String setter, Class<? extends ComponentEvent> event) {
        var call = mockingDetails(dialog).getInvocations().stream()
            .filter(invocation -> invocation.getMethod().getName().equals(setter)).findFirst().orElseThrow();
        ((ComponentEventListener) call.getArgument(1)).onComponentEvent(mock(event));
    }
    private static void cancel(ConfirmDialog dialog) { answer(dialog, "setCancelButton", ConfirmDialog.CancelEvent.class); }
    private static void discard(ConfirmDialog dialog) { answer(dialog, "setRejectButton", ConfirmDialog.RejectEvent.class); }
    private static void confirm(ConfirmDialog dialog) { answer(dialog, "setConfirmButton", ConfirmDialog.ConfirmEvent.class); }

    @SuppressWarnings("unchecked")
    private MasterDetailForm<Document> master(EmbeddedItemHost<Document> host) {
        var list = (org.ipro.form.builtin.ListForm<Document, Long>) mock(org.ipro.form.builtin.ListForm.class);
        when(list.getElement()).thenReturn(new Element("div"));
        when(list.findVisible(anyLong())).thenAnswer(call -> records.get(call.getArgument(0)));
        var master = new MasterDetailForm<>(list, host, id -> Map.of());
        saved = master::saved;
        ui.add(master);
        return master;
    }
    private static java.util.stream.Stream<com.vaadin.flow.component.Component> tree(com.vaadin.flow.component.Component root) {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(root), root.getChildren().flatMap(EmbeddedItemHostTest::tree));
    }
    private void toolbar(String label) {
        tree(current()).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast)
            .filter(button -> label.equals(button.getText()) || label.equals(button.getElement().getAttribute("aria-label")))
            .findFirst().orElseThrow().click();
    }
    private void flush() { ui.getInternals().getStateTree().runExecutionsBeforeClientResponse(); }

    @Test void masterSaveReconcilesOnceIncludingDeferredResponseAndNextSave() {
        var host = host(); var master = master(host); open(host, null); current().name.setValue("First");
        assertThat(master.save().success()).isTrue(); flush();
        verify(master.list(), times(1)).findVisible(42L);
        verify(master.list(), times(1)).restoreSelectedPosition();
        current().name.setValue("Second"); assertThat(master.save().success()).isTrue(); flush();
        verify(master.list(), times(2)).findVisible(42L);
        verify(writes, times(2)).save(any(Document.class), anyList(), eq(EventSource.UI));
        assertThat(notifications).hasValue(2);
    }

    @Test void deferredReconcileFailureEnablesRetryAndRetryNeverRepeatsWriteOrCallback() {
        var host = host(); var master = master(host); open(host, null); current().name.setValue("Written");
        doThrow(new IllegalStateException("position failed")).doNothing().when(master.list()).restoreSelectedPosition();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            host.guarded(() -> { }, ignored -> { });
            confirm(question(dialogs));
        }
        flush();
        assertThat(master.isRecoveryRequired()).isTrue();
        assertThat(tree(master).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast)
            .anyMatch(button -> button.isVisible() && "Повторить обновление списка".equals(button.getText()))).isTrue();
        master.retryListRefresh(); flush();
        assertThat(master.isRecoveryRequired()).isFalse();
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
        assertThat(notifications).hasValue(1);
    }

    @Test void synchronousReconcileAndFailedRetryKeepRecoveryUntilSuccessfulRetry() {
        var host = host(); var master = master(host); open(host, null); current().name.setValue("Written");
        doThrow(new IllegalStateException("first")).doThrow(new IllegalStateException("retry")).doNothing()
            .when(master.list()).restoreSelectedPosition();
        master.save(); assertThat(master.isRecoveryRequired()).isTrue();
        master.retryListRefresh(); assertThat(master.isRecoveryRequired()).isTrue();
        master.retryListRefresh(); flush(); assertThat(master.isRecoveryRequired()).isFalse();
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
        assertThat(notifications).hasValue(1);
    }

    @Test void recoveryToolbarShowsBlockedSaveAndCloseUsesMasterQuestion() {
        var host = host(); var master = master(host); open(host, null); current().name.setValue("Written");
        doThrow(new IllegalStateException("refresh failed")).when(master.list()).refreshSavedItem(any());
        master.save(); assertThat(master.isRecoveryRequired()).isTrue();
        toolbar("Записать");
        assertThat(tree(host).filter(com.vaadin.flow.component.html.Span.class::isInstance)
            .map(com.vaadin.flow.component.html.Span.class::cast)
            .anyMatch(span -> span.isVisible() && span.getText().contains("Обновите список"))).isTrue();
        toolbar("Записать и закрыть"); assertThat(host.isOpened()).isTrue();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            toolbar("Закрыть"); assertThat(dialogs.constructed()).hasSize(1);
            cancel(question(dialogs)); assertThat(host.isOpened()).isTrue();
            toolbar("Закрыть"); discard(question(dialogs)); assertThat(host.isOpened()).isFalse();
        }
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
        assertThat(notifications).hasValue(1);
    }

    @Test void ordinaryToolbarSaveAndCloseStillClearsSlotAndSelectionOnce() {
        var host = host(); var master = master(host); open(host, null); current().name.setValue("Written");
        toolbar("Записать и закрыть"); flush();
        assertThat(host.isOpened()).isFalse(); assertThat(master.isRecoveryRequired()).isFalse();
        verify(master.list()).requestSelection(null);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
        assertThat(notifications).hasValue(1);
    }

    @Test void detachedMasterSaveReconcilesWithoutClientResponse() {
        var host = host(); var master = master(host); ui.remove(master);
        open(host, null); current().name.setValue("Written"); master.save();
        verify(master.list()).findVisible(42L); verify(master.list()).restoreSelectedPosition();
        assertThat(master.isRecoveryRequired()).isFalse();
    }

    @Test void ownerRecoveryLatchBlocksToolbarSaveAndTransitionBeforeAnyDirtyQuestion() {
        var host = host(); open(host, null); current().name.setValue("Post-commit draft"); host.requireTransitionReady(() -> false);
        assertThat(host.save().success()).isFalse();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            assertThat(open(host, 7L).status()).isEqualTo(RECOVERY_REQUIRED);
            var outcomes = new ArrayList<EmbeddedItemHost.Outcome>(); host.requestClose(outcomes::add);
            assertThat(outcomes.getFirst().status()).isEqualTo(RECOVERY_REQUIRED); assertThat(dialogs.constructed()).isEmpty();
        }
        assertThat(current().name.getValue()).isEqualTo("Post-commit draft"); verifyNoInteractions(writes);
    }

    @Test void constructionIsEmptyAndDoesNotResolveOrRead() {
        var host = host(); assertThat(host.isOpened()).isFalse(); assertThat(host.entity()).isEmpty();
        assertThat(host.isDirty()).isFalse(); assertThat(host.save().success()).isFalse();
        verifyNoInteractions(resolver, reads, writes);
    }

    @Test void existingReadUsesVariantDependenciesOnceAndFinalModeBeforeOpen() {
        var d = record(7, "canonical"); records.put(7L, d);
        when(resolver.itemReadPaths(eq(Document.class), eq("v"), anyMap())).thenReturn(List.of("dependency"));
        when(reads.findById(7L, List.of("dependency"))).thenReturn(Optional.of(d));
        when(access.readOnlyReason(any(), eq(d))).thenReturn(ReadOnlyReason.typeReadOnly());
        var host = host(); assertThat(open(host, 7L).status()).isEqualTo(OPENED);
        assertThat(host.isReadOnly()).isTrue(); assertThat(current().preparedReadOnly).isTrue();
        assertThat(current().states).hasSize(1); assertThat(host.isDirty()).isFalse();
        verify(reads).findById(7L, List.of("dependency")); verify(reads, never()).findById(any(Object.class));
    }

    @Test void unavailableAndDeniedOpenNeverCreateEditableFallback() {
        var host = host(); assertThat(open(host, 404L).status()).isEqualTo(NOT_FOUND);
        assertThat(host.entity()).isEmpty(); assertThat(built).isEmpty();
        when(access.blockReasonIfCannotCreate(any())).thenReturn("create denied");
        assertThat(open(host, null).status()).isEqualTo(DENIED); assertThat(host.isOpened()).isFalse();
        verify(resolver, never()).resolveItemForm(any(), any(), any(), any()); verifyNoInteractions(writes);
    }

    @Test void cleanReplacementAndRepeatedIdentityDisposeOnlyTheReplacedOpening() {
        records.put(7L, record(7, "first")); records.put(8L, record(8, "second"));
        var host = host(); open(host, 7L); var first = current();
        assertThat(open(host, 7L).status()).isEqualTo(OPENED); assertThat(built).hasSize(1);
        assertThat(open(host, 8L).status()).isEqualTo(OPENED); assertThat(first.disposed).hasValue(1);
        assertThat(host.entity().orElseThrow().getId()).isEqualTo(8L); assertThat(current().disposed).hasValue(0);
        verify(reads, times(1)).findById((Object) 7L);
    }

    @Test void twoIndependentHostsSurviveHideDetachAndReattachWithoutDisposalOrPrepare() {
        var first = host(); var second = host(); open(first, null); var one = current(); open(second, null); var two = current();
        ui.add(first, second); one.name.setValue("first draft"); two.name.setValue("second draft");
        first.setVisible(false); ui.remove(first); ui.add(first); first.setVisible(true);
        assertThat(one.name.getValue()).isEqualTo("first draft"); assertThat(two.name.getValue()).isEqualTo("second draft");
        assertThat(one.states).hasSize(1); assertThat(two.states).hasSize(1);
        assertThat(one.disposed).hasValue(0); assertThat(two.disposed).hasValue(0);
    }

    @Test void cancelAndConcurrentRequestsKeepOriginalDraftAndIgnoreStaleConfirmation() {
        var host = host(); open(host, null); var original = current(); original.name.setValue("draft");
        var outcomes = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            host.open(7L, outcomes::add); assertThat(outcomes).isEmpty(); assertThat(host.isTransitionPending()).isTrue();
            assertThat(open(host, 8L).status()).isEqualTo(BUSY); assertThat(dialogs.constructed()).hasSize(1);
            cancel(question(dialogs)); confirm(question(dialogs)); discard(question(dialogs));
        }
        assertThat(outcomes).singleElement().satisfies(o -> assertThat(o.status()).isEqualTo(CANCELLED));
        assertThat(host.isTransitionPending()).isFalse(); assertThat(original.name.getValue()).isEqualTo("draft");
        assertThat(original.disposed).hasValue(0); verifyNoInteractions(writes);
    }

    @Test void targetMissingAfterConsentKeepsOriginalDraftAndDoesNotDisposeIt() {
        var host = host(); open(host, null); var original = current(); original.name.setValue("draft");
        var outcomes = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            host.open(404L, outcomes::add); discard(question(dialogs));
        }
        assertThat(outcomes.getFirst().status()).isEqualTo(NOT_FOUND);
        assertThat(original.name.getValue()).isEqualTo("draft"); assertThat(original.disposed).hasValue(0);
        assertThat(host.entity().orElseThrow()).isSameAs(original.peekEntity()); assertThat(host.isDirty()).isTrue();
    }

    @Test void targetPrepareFailureCleansCandidateAndRetainsPreviousOpening() {
        records.put(8L, record(8, "target")); var host = host(); open(host, null); var original = current();
        var broken = card(); broken.failOpen = true; supplied.add(broken);
        assertThat(open(host, 8L).status()).isEqualTo(FAILED);
        assertThat(original.disposed).hasValue(0); assertThat(broken.disposed).hasValue(1);
        assertThat(host.entity().orElseThrow()).isSameAs(original.peekEntity());
    }

    @Test void saveAndTransitionWritesOnceAppliesNewIdAndAttemptsCallbackOnce() {
        records.put(8L, record(8, "target")); var host = host(); open(host, null); var original = current();
        original.name.setValue("written"); original.password.setValue("secret");
        var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            host.open(8L, results::add); confirm(question(dialogs)); confirm(question(dialogs));
        }
        assertThat(results).singleElement().satisfies(r -> assertThat(r.status()).isEqualTo(OPENED));
        assertThat(original.peekEntity().getId()).isEqualTo(42L); assertThat(original.password.isEmpty()).isTrue();
        assertThat(original.disposed).hasValue(1); assertThat(notifications).hasValue(1);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void validationFailureCancelsTransitionKeepsInputAndDoesNotWrite() {
        var host = host(); open(host, null); var original = current(); original.name.setValue("draft");
        original.name.setInvalid(true); original.name.setErrorMessage("invalid");
        var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.open(8L, results::add); confirm(question(dialogs)); }
        assertThat(results.getFirst().status()).isEqualTo(CANCELLED); assertThat(host.isOpened()).isTrue();
        assertThat(original.name.getValue()).isEqualTo("draft"); assertThat(original.disposed).hasValue(0); verifyNoInteractions(writes);
    }

    @Test void versionConflictCancelsTransitionWithoutLosingPasswordDraft() {
        var host = host(); open(host, null); var original = current(); original.password.setValue("secret draft");
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI)))
            .thenThrow(new ObjectOptimisticLockingFailureException(Document.class, 7L));
        var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.requestClose(results::add); confirm(question(dialogs)); }
        assertThat(results.getFirst().status()).isEqualTo(CANCELLED); assertThat(host.isRecoveryRequired()).isFalse();
        assertThat(original.password.getValue()).isEqualTo("secret draft"); assertThat(notifications).hasValue(0);
    }

    @Test void committedStateFailureStopsTransitionThenRecoveryCancelsItWithoutAnotherWrite() {
        records.put(8L, record(8, "target")); var host = host(); open(host, null); var original = current();
        original.name.setValue("written"); original.failState = true;
        var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.open(8L, results::add); confirm(question(dialogs)); }
        assertThat(results.getFirst().status()).isEqualTo(RECOVERY_REQUIRED); assertThat(host.isRecoveryRequired()).isTrue();
        assertThat(host.entity().orElseThrow().getId()).isEqualTo(42L); assertThat(host.save().committed()).isTrue();
        assertThat(host.doSave()).isFalse(); assertThat(notifications).hasValue(0);
        original.failState = false; original.password.setValue("input after failure"); results.clear();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.open(8L, results::add); confirm(question(dialogs)); }
        assertThat(results.getFirst().status()).isEqualTo(CANCELLED); assertThat(host.entity().orElseThrow().getId()).isEqualTo(42L);
        assertThat(original.password.isEmpty()).isTrue(); assertThat(host.isDirty()).isFalse(); assertThat(notifications).hasValue(1);
        assertThat(open(host, 8L).status()).isEqualTo(OPENED);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void recoveryReadFailureKeepsReceiptAndRetryBlockEvenForSameRecordRequest() {
        var host = host(); open(host, null); var original = current(); original.failState = true;
        assertThat(host.save()).isInstanceOf(FormSaveResult.CommittedUiFailure.class); records.remove(42L);
        var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.open(42L, results::add); confirm(question(dialogs)); }
        assertThat(results.getFirst().status()).isEqualTo(RECOVERY_REQUIRED); assertThat(host.isRecoveryRequired()).isTrue();
        assertThat(host.doSave()).isFalse(); assertThat(original.disposed).hasValue(0);
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test @SuppressWarnings("unchecked")
    void rowApplyFailureRecoversHeaderAndAttachedRowsThroughTheSharedController() {
        var prepared = card(); supplied.add(prepared);
        ItemTable<Row, Document> table = mock(ItemTable.class); when(table.getElement()).thenReturn(new Element("div"));
        when(table.getRowClass()).thenReturn(Row.class); when(table.getRows()).thenReturn(List.of()); when(table.validateRows(any())).thenReturn(List.of());
        prepared.addTableSection("rows", table); var descriptor = mock(TableSectionMetadataInfo.class);
        doReturn(Row.class).when(descriptor).getRowClass(); when(sections.forOwner(Document.class)).thenReturn(List.of(descriptor));
        var persisted = record(42, "written"); records.put(42L, persisted);
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI))).thenReturn(
            new MetadataDrivenAggregateSaveService.AggregateSaveResult<>(persisted,
                List.of(new MetadataDrivenAggregateSaveService.SectionResult(Row.class, List.of()))));
        doThrow(new IllegalStateException("row apply failed")).when(table).applyPersistedRows(persisted, List.of());
        var host = host(); open(host, null);
        var result = (FormSaveResult.CommittedUiFailure<Document>) host.save(); assertThat(result.phase()).isEqualTo(FormSaveResult.Phase.APPLY);
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.requestClose(ignored -> { }); confirm(question(dialogs)); }
        assertThat(host.isRecoveryRequired()).isFalse(); verify(table).setParent(persisted);
        assertThat(host.isOpened()).isTrue(); verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void uncertainOutcomeNeedsExplicitCloseAndCannotBeRewritten() {
        var host = host(); open(host, null);
        when(writes.save(any(Document.class), anyList(), eq(EventSource.UI)))
            .thenThrow(new org.springframework.transaction.TransactionSystemException("unknown"));
        assertThat(host.save().outcomeKnown()).isFalse(); var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            host.requestClose(results::add); cancel(question(dialogs)); assertThat(results.getFirst().status()).isEqualTo(RECOVERY_REQUIRED);
            host.requestClose(results::add); discard(question(dialogs));
        }
        assertThat(results.getLast().status()).isEqualTo(CLOSED); assertThat(host.entity()).isEmpty();
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void notificationFailureStaysSuccessAndCannotReenterTheSlotDuringSave() {
        var host = host(); open(host, null); var reentrant = new ArrayList<EmbeddedItemHost.Outcome>();
        saved = d -> { host.open(8L, reentrant::add); throw new IllegalStateException("list refresh failed"); };
        assertThat(host.save().success()).isTrue(); assertThat(host.save().success()).isTrue();
        assertThat(notifications).hasValue(1); assertThat(reentrant.getFirst().status()).isEqualTo(BUSY);
        assertThat(host.isRecoveryRequired()).isFalse(); assertThat(host.isOpened()).isTrue();
        assertThat(host.title()).isEqualTo("#42 (Card (v))");
        verify(writes, times(1)).save(any(Document.class), anyList(), eq(EventSource.UI));
    }

    @Test void explicitCloseDisposesOnceNotifiesOnceThenAllowsFinalOwnerTeardown() {
        var host = host(); open(host, null); var original = current(); var closed = new AtomicInteger();
        host.addClosedListener(closed::incrementAndGet); var removed = host.addClosedListener(() -> { throw new AssertionError("removed"); }); removed.remove();
        assertThatThrownBy(host::dispose).isInstanceOf(IllegalStateException.class);
        var results = new ArrayList<EmbeddedItemHost.Outcome>(); host.requestClose(results::add);
        assertThat(results.getFirst().status()).isEqualTo(CLOSED); assertThat(original.disposed).hasValue(1); assertThat(closed).hasValue(1);
        host.dispose(); host.dispose(); assertThat(open(host, null).status()).isEqualTo(FAILED);
    }

    @Test void closeEventPrecedesCompletionAndMayDisposeWithoutLosingItsNotification() {
        var host = host(); open(host, null); var order = new ArrayList<String>();
        var reentrant = new ArrayList<EmbeddedItemHost.Outcome>();
        host.addClosedListener(() -> { order.add("closed"); host.open(7L, reentrant::add); host.dispose(); });
        host.requestClose(result -> { order.add("completed"); assertThat(result.status()).isEqualTo(CLOSED); });
        assertThat(order).containsExactly("closed", "completed"); assertThat(reentrant.getFirst().status()).isEqualTo(BUSY);
        assertThat(open(host, null).status()).isEqualTo(FAILED);
    }

    @Test void removingOneListenerRegistrationTwiceKeepsTheOtherRegistration() {
        var host = host(); open(host, null); var calls = new AtomicInteger(); Runnable listener = calls::incrementAndGet;
        var first = host.addClosedListener(listener); host.addClosedListener(listener); first.remove(); first.remove();
        host.requestClose(ignored -> { }); assertThat(calls).hasValue(1);
    }

    @Test void asynchronousReadFailureReleasesPendingRequestAndRetainsDraftForAnotherDecision() {
        var host = host(); open(host, null); ui.add(host); var original = current(); original.name.setValue("draft");
        doThrow(new IllegalStateException("detail unavailable")).when(reads).findById((Object) 8L);
        var outcomes = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.open(8L, outcomes::add); discard(question(dialogs)); }
        assertThat(outcomes.getFirst().status()).isEqualTo(FAILED); assertThat(host.isTransitionPending()).isFalse();
        assertThat(original.name.getValue()).isEqualTo("draft"); assertThat(original.disposed).hasValue(0);
        assertThat(original.getParent()).isPresent();
        doReturn(Optional.of(record(8L, "available again"))).when(reads).findById((Object) 8L);
        try (var dialogs = mockConstruction(ConfirmDialog.class)) { host.open(8L, outcomes::add); discard(question(dialogs)); }
        assertThat(outcomes.getLast().status()).isEqualTo(OPENED); assertThat(original.disposed).hasValue(1); verifyNoInteractions(writes);
    }

    @Test void parametersAreSnapshottedWhileGuardIsPendingAndPresetUsesTheStandardAdapter() {
        var host = host(); open(host, null); current().name.setValue("draft");
        var preset = new Document(); preset.name = "preset";
        Map<String, Object> parameters = new HashMap<>(); parameters.put("presetEntity", preset);
        var results = new ArrayList<EmbeddedItemHost.Outcome>();
        try (var dialogs = mockConstruction(ConfirmDialog.class)) {
            host.open(null, parameters, results::add); parameters.clear(); discard(question(dialogs));
        }
        assertThat(results.getFirst().status()).isEqualTo(OPENED); assertThat(current().name.getValue()).isEqualTo("preset");
        assertThat(host.entity().orElseThrow()).isSameAs(preset);
    }
}
