package org.ip.form;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.VaadinSessionState;
import org.ip.Application;
import org.ip.config.DataInitializer;
import org.ip.model.NomAttributeValue;
import org.ip.model.NomSklAttribute;
import org.ip.model.Nomenclature;
import org.ip.model.UnitOfMeasurement;
import org.ip.repository.UnitOfMeasurementRepository;
import org.ip.service.NomSklAttributeService;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.data.EntityDataAccess;
import org.ipro.events.EventSource;
import org.ipro.form.FormSaveResult;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.coordinator.EmbeddedItemHost;
import org.ipro.form.coordinator.MasterDetailForm;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.rls.AccessGrantRepository;
import org.ipro.rls.RlsTestFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.ipro.form.coordinator.EmbeddedItemHost.Status.*;

/** Public consumer: no FormCoordinator, resolver, service locator or UI save adapter. No test transaction. */
@SpringBootTest(classes = Application.class)
class NomenclatureMasterDetailIT {
    @MockitoBean DataInitializer initializer;
    @MockitoSpyBean NomSklAttributeService bindings;
    @Autowired org.springframework.beans.factory.ObjectProvider<FormNavigator> navigation;
    private FormNavigator navigator;
    @Autowired MetadataDrivenAggregateSaveService aggregates;
    @Autowired UnitOfMeasurementRepository units;
    @Autowired EntityDataAccess access;
    @Autowired AccessGrantRepository grants;
    @Autowired jakarta.persistence.EntityManagerFactory entityManagerFactory;
    private UI ui;
    private VaadinSession previousSession;
    private UI previousUi;
    private final List<EmbeddedItemHost<Nomenclature>> hosts = new ArrayList<>();

    @BeforeEach @SuppressWarnings({"rawtypes", "unchecked"}) // Mockito erases VaadinSession's Class<T> attribute key.
    void setup() {
        previousUi = UI.getCurrent(); previousSession = VaadinSession.getCurrent(); ui = new UI();
        var session = mock(VaadinSession.class);
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class, RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        when(session.getResourceRegistry()).thenReturn(new com.vaadin.flow.server.StreamResourceRegistry(session));
        when(session.getState()).thenReturn(VaadinSessionState.OPEN); when(session.hasLock()).thenReturn(true);
        when(session.getLockInstance()).thenReturn(new ReentrantLock());
        Map<Class<?>, Object> attributes = new HashMap<>();
        when(session.getAttribute(any(Class.class))).thenAnswer(a -> attributes.get(a.getArgument(0)));
        doAnswer(a -> { attributes.put(a.getArgument(0), a.getArgument(1)); return null; }).when(session).setAttribute(any(Class.class), any());
        ui.getInternals().setSession(session); VaadinSession.setCurrent(session); UI.setCurrent(ui);
        String actor = RlsTestFixture.authenticateAsSuperuser(grants);
        RlsTestFixture.grantC5EntityRead(grants, actor, Nomenclature.class, NomSklAttribute.class, UnitOfMeasurement.class);
        navigator = navigation.getObject();
    }
    @AfterEach void clear() {
        hosts.clear(); UI.setCurrent(previousUi); VaadinSession.setCurrent(previousSession); SecurityContextHolder.clearContext();
    }
    private Nomenclature fixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        var unit = units.save(new UnitOfMeasurement("u" + suffix, "Unit " + suffix, "U" + suffix));
        return aggregates.save(new Nomenclature("N" + suffix, "Before " + suffix, unit),
            List.of(MetadataDrivenAggregateSaveService.SectionInput.attached(NomAttributeValue.class, List.of())), EventSource.UI).aggregate();
    }
    private EmbeddedItemHost<Nomenclature> host(AtomicInteger notifications) {
        var host = navigator.createEmbeddedItemHost(Nomenclature.class, null, n -> notifications.incrementAndGet()); hosts.add(host); return host;
    }
    private static EmbeddedItemHost.Outcome open(EmbeddedItemHost<Nomenclature> host, Long id, Map<String, Object> parameters) {
        var results = new ArrayList<EmbeddedItemHost.Outcome>(); host.open(id, parameters, results::add); return results.getFirst();
    }
    private static Stream<Component> children(Component root) { return Stream.concat(Stream.of(root), root.getChildren().flatMap(NomenclatureMasterDetailIT::children)); }
    private static ItemForm<?> card(EmbeddedItemHost<?> host) { return children(host).filter(ItemForm.class::isInstance).map(ItemForm.class::cast).findFirst().orElseThrow(); }
    private static TextField name(EmbeddedItemHost<?> host) { return (TextField) card(host).getField("name"); }
    private ConfirmDialog question() {
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        return children(ui).filter(ConfirmDialog.class::isInstance).map(ConfirmDialog.class::cast)
            .filter(ConfirmDialog::isOpened).findFirst().orElseThrow();
    }
    private static void closeClean(EmbeddedItemHost<?> host) {
        var results = new ArrayList<EmbeddedItemHost.Outcome>(); host.requestClose(results::add);
        assertThat(results.getFirst().status()).isEqualTo(CLOSED); host.dispose();
    }

    private MasterDetailForm<Nomenclature> master() {
        var master = navigator.createMasterDetail(Nomenclature.class); ui.add(master); return master;
    }
    private static TextField name(MasterDetailForm<?> master) {
        return (TextField) children(master).filter(ItemForm.class::isInstance).map(ItemForm.class::cast).findFirst().orElseThrow().getField("name");
    }
    private static void answer(ConfirmDialog question, String action) {
        switch (action) {
            case "save" -> ComponentUtil.fireEvent(question, new ConfirmDialog.ConfirmEvent(question, true));
            case "discard" -> ComponentUtil.fireEvent(question, new ConfirmDialog.RejectEvent(question, true));
            case "cancel" -> ComponentUtil.fireEvent(question, new ConfirmDialog.CancelEvent(question, true));
            default -> throw new IllegalArgumentException(action);
        }
    }
    private static void command(MasterDetailForm<?> master, String label) {
        switch (label) {
            case "Создать" -> { master.list().getAddButton().click(); return; }
            case "Просмотр" -> { master.list().getOpenButton().click(); return; }
            case "Изменить" -> { master.list().getEditButton().click(); return; }
            case "Удалить" -> { master.list().getDeleteButton().click(); return; }
            case "Копировать" -> master.list().configureCommands(layout -> layout
                .include(org.ipro.form.action.CrudAction.COPY.id()).command(org.ipro.form.action.CrudAction.COPY.id()).onPanel().iconAndText());
        }
        children(master.list()).filter(com.vaadin.flow.component.button.Button.class::isInstance)
            .map(com.vaadin.flow.component.button.Button.class::cast).filter(b -> label.equals(b.getText()) || label.equals(b.getTooltip().getText())).findFirst().orElseThrow().click();
    }
    private static void selected(MasterDetailForm<Nomenclature> master, Nomenclature expected) {
        assertThat(master.entity()).isPresent(); assertThat(master.entity().orElseThrow().getId()).isEqualTo(expected.getId());
        assertThat(master.list().getSelectedItem().getId()).isEqualTo(expected.getId());
        assertThat(master.list().getGrid().asSingleSelect().getValue().getId()).isEqualTo(expected.getId());
    }

    @Test void cleanSelectRepeatedIdentityAndUnavailableTargetAreCoherent() {
        var a = fixture(); var b = fixture(); var master = master();
        var statistics = entityManagerFactory.unwrap(org.hibernate.SessionFactory.class).getStatistics();
        long start = statistics.getPrepareStatementCount(); master.select(a); long firstRead = statistics.getPrepareStatementCount() - start;
        selected(master, a); var field = name(master); clearInvocations(bindings); start = statistics.getPrepareStatementCount();
        master.select(a); assertThat(name(master)).isSameAs(field); verifyNoInteractions(bindings);
        System.out.println("EF107_READ_COUNTS prepared SQL during first select=" + firstRead + ", repeat select=" + (statistics.getPrepareStatementCount() - start));
        var missing = new Nomenclature(); missing.setId(Long.MAX_VALUE); master.select(missing);
        assertThat(master.lastOutcome().status()).isEqualTo(NOT_FOUND); selected(master, a); assertThat(name(master)).isSameAs(field);
        master.select(b); selected(master, b); assertThat(name(master)).isNotSameAs(field);
    }

    @Test void cancelMultipleSelectionAndStaleAnswerKeepFirstDraftAndSelection() {
        var a = fixture(); var b = fixture(); var c = fixture(); var master = master(); master.select(a);
        name(master).setValue("Draft retained"); master.list().getGrid().select(b); var first = question();
        master.list().getGrid().select(c); assertThat(master.lastOutcome().status()).isEqualTo(BUSY); selected(master, a);
        answer(first, "cancel"); answer(first, "save"); selected(master, a); assertThat(name(master).getValue()).isEqualTo("Draft retained");
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getName()).isEqualTo(a.getName());
        assertThat(master.isTransitionPending()).isFalse();
    }

    @Test void saveAndTransitionCommitsOnceAndRefreshDoesNotReplaceCurrentInput() {
        var a = fixture(); var b = fixture(); var master = master(); master.select(a); name(master).setValue("Committed by guard");
        master.select(b); answer(question(), "save"); selected(master, b);
        var written = access.detail(Nomenclature.class, a.getId()).orElseThrow(); assertThat(written.getName()).isEqualTo("Committed by guard");
        assertThat(written.getVersion()).isEqualTo(a.getVersion() + 1);
        var field = name(master); field.setValue("Unsaved after refresh"); master.list().refresh(); answer(question(), "cancel");
        assertThat(name(master)).isSameAs(field); selected(master, b);
        master.list().refresh(); answer(question(), "discard"); assertThat(name(master)).isSameAs(field);
        assertThat(field.getValue()).isEqualTo("Unsaved after refresh"); assertThat(master.isDirty()).isTrue(); selected(master, b);
    }

    @Test void dirtyFilterCancelRestoresEffectiveFilterAndConfirmedExclusionClearsDetail() {
        var a = fixture(); var b = fixture(); var master = master(); master.select(a); name(master).setValue("Draft filter");
        master.list().setContextFilter("id", b.getId()); answer(question(), "cancel");
        assertThat(master.list().getContextFilterValues()).doesNotContainKey("id"); selected(master, a);
        master.list().setContextFilter("id", b.getId()); answer(question(), "discard");
        assertThat(master.list().getContextFilterValues()).containsEntry("id", b.getId());
        assertThat(master.entity()).isEmpty(); assertThat(master.list().getSelectedItem()).isNull();
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getName()).isEqualTo(a.getName());
    }

    @Test void inlineFilterAndQuickSearchRollbackBeforeAnswer() {
        var a = fixture(); var master = master(); master.select(a); name(master).setValue("Draft inline");
        var column = master.list().getGrid().getColumnByKey("name");
        var filter = master.list().getGrid().getHeaderRows().stream().map(row -> row.getCell(column).getComponent())
            .filter(java.util.Objects::nonNull).flatMap(NomenclatureMasterDetailIT::children).filter(TextField.class::isInstance)
            .map(TextField.class::cast).findFirst().orElseThrow();
        filter.setValue("impossible-" + UUID.randomUUID());
        assertThat(filter.getValue()).isEmpty(); selected(master, a); answer(question(), "cancel");
        assertThat(master.list().findVisible(a.getId())).isNotNull();
        filter.setValue("impossible-" + UUID.randomUUID()); answer(question(), "discard");
        assertThat(filter.getValue()).startsWith("impossible-"); assertThat(master.entity()).isEmpty();
    }

    @Test void sortCancelAndSaveMovingRowRestoreIdentityAndPosition() {
        var a = fixture(); var b = fixture(); var master = master();
        master.list().setContextFilter("id", List.of(a.getId(), b.getId())); master.select(a); name(master).setValue("ZZZ new last");
        var column = master.list().getGrid().getColumnByKey("name");
        master.list().getGrid().sort(com.vaadin.flow.component.grid.GridSortOrder.asc(column).build()); answer(question(), "cancel");
        assertThat(master.list().getGrid().getSortOrder()).isEmpty(); selected(master, a);
        master.list().getGrid().sort(com.vaadin.flow.component.grid.GridSortOrder.asc(column).build()); answer(question(), "save");
        selected(master, a); assertThat(master.list().restoredPosition()).isEqualTo(1); assertThat(master.isDirty()).isFalse();
        name(master).setValue("AAA new first"); assertThat(master.save().success()).isTrue(); selected(master, a);
        assertThat(master.list().restoredPosition()).isEqualTo(0);
    }

    @Test void staleVersionBlocksTransitionWithoutLosingDraft() {
        var a = fixture(); var b = fixture(); var master = master(); master.select(a); name(master).setValue("Conflicting draft");
        var concurrent = access.detail(Nomenclature.class, a.getId()).orElseThrow(); concurrent.setName("Concurrent");
        aggregates.save(concurrent, List.of(MetadataDrivenAggregateSaveService.SectionInput.attached(NomAttributeValue.class, List.of())), EventSource.UI);
        master.select(b); answer(question(), "save"); selected(master, a); assertThat(master.isDirty()).isTrue();
        assertThat(name(master).getValue()).isEqualTo("Conflicting draft"); assertThat(master.lastOutcome().status()).isEqualTo(CANCELLED);
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getName()).isEqualTo("Concurrent");
    }

    @Test void committedCardFailureRecoversWithoutRepeatingWriteOrPendingTransition() {
        var a = fixture(); var b = fixture(); var master = master(); master.select(a); name(master).setValue("Committed recovery");
        NomSklAttributeService target = AopTestUtils.getUltimateTargetObject(bindings);
        doThrow(new IllegalStateException("post-commit attributes unavailable")).doCallRealMethod().when(target).findByNomenclature(any(Nomenclature.class));
        master.select(b); answer(question(), "save"); selected(master, a); assertThat(master.isRecoveryRequired()).isTrue();
        var version = access.detail(Nomenclature.class, a.getId()).orElseThrow().getVersion();
        assertThat(master.save().success()).isFalse(); master.select(b); answer(question(), "save");
        selected(master, a); assertThat(master.isRecoveryRequired()).isFalse(); assertThat(master.lastOutcome().status()).isEqualTo(CANCELLED);
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getVersion()).isEqualTo(version);
    }

    @Test void createCopyAndCloseUseTheSameHostAndGuard() {
        var a = fixture(); var master = master(); master.select(a); name(master).setValue("Old draft");
        command(master, "Создать"); answer(question(), "cancel"); selected(master, a);
        command(master, "Создать"); answer(question(), "discard"); assertThat(master.entity().orElseThrow().getId()).isNull();
        name(master).setValue("New draft"); master.select(a); answer(question(), "cancel"); assertThat(master.entity().orElseThrow().getId()).isNull();
        master.select(a); answer(question(), "discard"); command(master, "Копировать");
        assertThat(master.entity().orElseThrow().getId()).isNull(); assertThat(name(master).getValue()).isEqualTo(a.getName());
        name(master).setValue("Copy draft"); var outcomes = new ArrayList<EmbeddedItemHost.Outcome>();
        master.requestClose(outcomes::add); answer(question(), "cancel"); assertThat(outcomes.getFirst().status()).isEqualTo(CANCELLED);
        master.requestClose(outcomes::add); answer(question(), "discard"); assertThat(outcomes.getLast().status()).isEqualTo(CLOSED);
        master.dispose();
    }

    @Test void deleteCurrentIsGuardedBeforeServerDeleteAndConfirmationIsOneShot() {
        var a = fixture(); var master = master(); master.select(a); name(master).setValue("Draft before delete");
        command(master, "Удалить"); answer(question(), "save"); answer(question(), "cancel"); selected(master, a);
        assertThat(access.detail(Nomenclature.class, a.getId())).isPresent();
        command(master, "Удалить"); var delete = question(); answer(delete, "save"); answer(question(), "discard"); answer(delete, "save");
        assertThat(access.detail(Nomenclature.class, a.getId())).isEmpty(); assertThat(master.entity()).isEmpty(); assertThat(master.list().getSelectedItem()).isNull();
    }

    @Test void committedSaveAndListFailureBlockTransitionAndRetryOnlyReads() {
        var a = fixture(); var b = fixture(); var master = master(); master.select(a); name(master).setValue("Commit list failure");
        master.select(b); var saveQuestion = question(); var failures = new AtomicInteger();
        master.list().setPageReader((spec, tree, context, opaque, page, paths) -> {
            if (failures.getAndIncrement() == 0) throw new IllegalStateException("list temporarily unavailable");
            return org.springframework.data.domain.Page.empty(page);
        });
        answer(saveQuestion, "save"); selected(master, a);
        assertThat(master.lastOutcome().status()).isEqualTo(RECOVERY_REQUIRED); assertThat(master.isRecoveryRequired()).isTrue();
        var written = access.detail(Nomenclature.class, a.getId()).orElseThrow(); assertThat(written.getName()).isEqualTo("Commit list failure");
        assertThat(master.doSave()).isFalse(); master.select(b); selected(master, a);
        name(master).setValue("Post-failure draft must not be written");
        children(master).filter(com.vaadin.flow.component.button.Button.class::isInstance).map(com.vaadin.flow.component.button.Button.class::cast)
            .filter(button -> "Записать".equals(button.getText())).findFirst().orElseThrow().click();
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getVersion()).isEqualTo(written.getVersion());
        var outcomes = new ArrayList<EmbeddedItemHost.Outcome>(); master.requestClose(outcomes::add); var close = question();
        master.requestClose(outcomes::add); assertThat(outcomes.getFirst().status()).isEqualTo(BUSY);
        answer(close, "cancel"); answer(close, "discard"); selected(master, a);
        master.list().setPageReader(null); master.retryListRefresh(); selected(master, a); assertThat(master.isRecoveryRequired()).isFalse();
        assertThat(name(master).getValue()).isEqualTo("Post-failure draft must not be written");
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getVersion()).isEqualTo(written.getVersion());
        master.select(b); answer(question(), "discard"); selected(master, b);
    }

    @Test void viewingAndEditingUseOneSlotAndReadOnlyCannotSave() {
        var a = fixture(); var originalContext = SecurityContextHolder.getContext();
        String reader = "reader-" + UUID.randomUUID();
        var readerContext = SecurityContextHolder.createEmptyContext(); readerContext.setAuthentication(new UsernamePasswordAuthenticationToken(reader, "unused", List.of()));
        SecurityContextHolder.setContext(readerContext);
        RlsTestFixture.grantC5EntityRead(grants, reader, Nomenclature.class, NomSklAttribute.class, UnitOfMeasurement.class);
        var master = master(); master.select(a); command(master, "Просмотр");
        assertThat(master.isReadOnly()).isTrue(); name(master).setValue("Forbidden"); assertThat(master.save().success()).isFalse();
        SecurityContextHolder.setContext(originalContext); master.list().setReadOnly(false);
        command(master, "Изменить"); answer(question(), "save"); assertThat(master.isReadOnly()).isFalse(); selected(master, a);
        assertThat(children(master).filter(ItemForm.class::isInstance)).hasSize(1);
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getName()).isEqualTo(a.getName());
    }

    @Test void writeThroughBindingSurvivesDiscardOfHeaderDraft() {
        var a = fixture(); var b = fixture(); String actor = SecurityContextHolder.getContext().getAuthentication().getName();
        RlsTestFixture.grantC5EntityRead(grants, actor, org.ip.model.AttributeType.class);
        var type = access.create(org.ip.model.AttributeType.class, new org.ip.model.AttributeType("T" + UUID.randomUUID().toString().substring(0, 8), "Attribute", org.ip.model.AttributeValueType.STRING));
        var master = master(); master.select(a); name(master).setValue("Discard header only");
        bindings.bind(a, type, true); master.select(b); answer(question(), "discard"); selected(master, b);
        assertThat(bindings.findByNomenclature(a)).singleElement().satisfies(binding -> assertThat(binding.getAttrType().getId()).isEqualTo(type.getId()));
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getName()).isEqualTo(a.getName());
    }

    @SuppressWarnings("unchecked")
    private static void unit(MasterDetailForm<?> master, UnitOfMeasurement unit) {
        var card = children(master).filter(ItemForm.class::isInstance).map(ItemForm.class::cast).findFirst().orElseThrow();
        ((org.ipro.form.EntityField<UnitOfMeasurement>) card.getField("unitOfMeasurement")).setValue(unit);
    }
    @Test void newSaveWithoutTransitionAssignsIdentityAndSelectsTheSavedRow() {
        var a = fixture(); var master = master(); command(master, "Создать"); name(master).setValue("New standalone"); unit(master, a.getUnitOfMeasurement());
        assertThat(master.save().success()).isTrue(); var saved = master.entity().orElseThrow();
        assertThat(saved.getId()).isNotNull(); selected(master, saved); assertThat(master.isDirty()).isFalse();
        var version = access.detail(Nomenclature.class, saved.getId()).orElseThrow().getVersion();
        assertThat(master.doSave()).isTrue(); assertThat(access.detail(Nomenclature.class, saved.getId()).orElseThrow().getVersion()).isEqualTo(version);
    }
    @Test void newDraftSaveAndTransitionUsesAssignedIdentityAndKeepsTargetSelected() {
        var a = fixture(); var master = master(); command(master, "Создать"); name(master).setValue("New before transition"); unit(master, a.getUnitOfMeasurement());
        master.select(a); answer(question(), "save"); selected(master, a);
        assertThat(master.list().getGrid().getDataProvider().fetch(new com.vaadin.flow.data.provider.Query<>()).map(Nomenclature::getName))
            .contains("New before transition");
    }
    @Test void validationFailureKeepsDraftAndDoesNotAdvanceVersion() {
        var a = fixture(); var b = fixture(); var master = master(); master.select(a); name(master).setValue("");
        master.select(b); answer(question(), "save"); selected(master, a);
        assertThat(master.isDirty()).isTrue(); assertThat(name(master).getValue()).isEmpty();
        assertThat(access.detail(Nomenclature.class, a.getId()).orElseThrow().getVersion()).isEqualTo(a.getVersion());
    }
    @Test void savedRowLeavingFilterClosesDetailWithoutSecondWrite() {
        var a = fixture(); var master = master(); master.list().setContextFilter("name", a.getName()); master.select(a);
        name(master).setValue("Now outside filter"); assertThat(master.save().success()).isTrue();
        assertThat(master.entity()).isEmpty(); assertThat(master.list().getSelectedItem()).isNull(); assertThat(master.list().restoredPosition()).isNull();
        var written = access.detail(Nomenclature.class, a.getId()).orElseThrow(); assertThat(written.getName()).isEqualTo("Now outside filter");
        assertThat(written.getVersion()).isEqualTo(a.getVersion() + 1);
    }
    @Test void programmaticTargetOutsideEffectiveListCannotReplaceCurrentDraft() {
        var a = fixture(); var b = fixture(); var master = master(); master.list().setContextFilter("id", a.getId()); master.select(a);
        name(master).setValue("Keep draft"); master.select(b); selected(master, a);
        assertThat(master.lastOutcome().status()).isEqualTo(NOT_FOUND); assertThat(name(master).getValue()).isEqualTo("Keep draft");
    }
    @Test void ordinaryWorkshopStillBuildsItsRealReadOnlyDetailAndRefreshClearsSelection() {
        String actor = SecurityContextHolder.getContext().getAuthentication().getName();
        RlsTestFixture.grantC5EntityRead(grants, actor, org.ip.model.Workshop.class, org.ip.model.ReceivingDocument.class);
        var workshop = access.create(org.ip.model.Workshop.class, new org.ip.model.Workshop("W" + UUID.randomUUID().toString().substring(0, 8), "Workshop"));
        org.ipro.form.builtin.ListForm<org.ip.model.Workshop, Long> list = navigator.createListForm(org.ip.model.Workshop.class); ui.add(list);
        assertThat(children(list).filter(com.vaadin.flow.component.tabs.Tab.class::isInstance).map(com.vaadin.flow.component.tabs.Tab.class::cast)
            .map(com.vaadin.flow.component.tabs.Tab::getLabel)).contains("Входящие накладные", "Поступление по номенклатуре");
        list.getGrid().select(workshop); assertThat(list.getSelectedItem()).isSameAs(workshop);
        list.refresh(); assertThat(list.getSelectedItem()).isNull();
    }
}
