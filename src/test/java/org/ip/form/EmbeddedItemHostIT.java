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
class EmbeddedItemHostIT {
    @MockitoBean DataInitializer initializer;
    @MockitoSpyBean NomSklAttributeService bindings;
    @Autowired org.springframework.beans.factory.ObjectProvider<FormNavigator> navigation;
    private FormNavigator navigator;
    @Autowired MetadataDrivenAggregateSaveService aggregates;
    @Autowired UnitOfMeasurementRepository units;
    @Autowired EntityDataAccess access;
    @Autowired AccessGrantRepository grants;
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
    private static Stream<Component> children(Component root) { return Stream.concat(Stream.of(root), root.getChildren().flatMap(EmbeddedItemHostIT::children)); }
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

    @Test void facadeCreatesIndependentEditorsAndDetachDoesNotReloadOrDisposeThem() {
        var firstRecord = fixture(); var secondRecord = fixture();
        var firstCount = new AtomicInteger(); var secondCount = new AtomicInteger(); var first = host(firstCount); var second = host(secondCount);
        assertThat(open(first, firstRecord.getId(), null).status()).isEqualTo(OPENED);
        assertThat(open(second, secondRecord.getId(), null).status()).isEqualTo(OPENED);
        ui.add(first, second); clearInvocations(bindings);
        name(first).setValue("Written " + firstRecord.getId()); ui.remove(first); ui.add(first);
        verifyNoInteractions(bindings); assertThat(first.isDirty()).isTrue(); assertThat(second.isDirty()).isFalse();
        assertThat(first.save().success()).isTrue(); assertThat(firstCount).hasValue(1); assertThat(secondCount).hasValue(0);
        assertThat(access.detail(Nomenclature.class, firstRecord.getId()).orElseThrow().getName()).isEqualTo("Written " + firstRecord.getId());
        assertThat(name(second).getValue()).isEqualTo(secondRecord.getName()); closeClean(first); closeClean(second);
    }

    @Test void realCommitAndSavedReaderFailureRecoverInTheSameHostWithoutRepeatWriteOrTransition() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        var original = fixture(); var target = fixture(); var notifications = new AtomicInteger(); var host = host(notifications);
        open(host, original.getId(), null); ui.add(host); String written = "Committed " + original.getId(); name(host).setValue(written);
        // Stub the spy behind the proxy: the telemetry/security advice itself reads mocked VaadinSession.
        NomSklAttributeService bindingTarget = AopTestUtils.getUltimateTargetObject(bindings);
        doThrow(new IllegalStateException("attributes read failed after commit")).doCallRealMethod()
            .when(bindingTarget).findByNomenclature(any(Nomenclature.class));
        var result = host.save(); assertThat(result).isInstanceOf(FormSaveResult.CommittedUiFailure.class);
        assertThat(result.committed()).isTrue(); assertThat(host.isRecoveryRequired()).isTrue(); assertThat(notifications).hasValue(0);
        var committed = access.detail(Nomenclature.class, original.getId()).orElseThrow();
        assertThat(committed.getName()).isEqualTo(written); var version = committed.getVersion();
        assertThat(host.doSave()).isFalse(); assertThat(host.save()).isSameAs(result);
        var outcomes = new ArrayList<EmbeddedItemHost.Outcome>(); host.open(target.getId(), outcomes::add);
        assertThat(outcomes).isEmpty(); var question = question();
        assertThat(question.getElement().getProperty("header")).isEqualTo("Данные уже записаны");
        ComponentUtil.fireEvent(question, new ConfirmDialog.ConfirmEvent(question, true));
        assertThat(outcomes).singleElement().satisfies(o -> assertThat(o.status()).isEqualTo(CANCELLED));
        assertThat(host.entity().orElseThrow().getId()).isEqualTo(original.getId());
        assertThat(host.isRecoveryRequired()).isFalse(); assertThat(host.isDirty()).isFalse(); assertThat(notifications).hasValue(1);
        assertThat(name(host).getValue()).isEqualTo(written); assertThat(host.save().success()).isTrue(); assertThat(notifications).hasValue(1);
        assertThat(access.detail(Nomenclature.class, original.getId()).orElseThrow().getVersion()).isEqualTo(version);
        closeClean(host);
    }

    @Test void missingRecordAndDeniedCreationRemainAnEmptyNonEditableSlot() {
        var host = host(new AtomicInteger()); assertThat(open(host, Long.MAX_VALUE, null).status()).isEqualTo(NOT_FOUND);
        assertThat(host.isOpened()).isFalse(); assertThat(children(host).noneMatch(ItemForm.class::isInstance)).isTrue();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("no-grants-" + UUID.randomUUID(), "unused", List.of()));
        assertThat(open(host, null, null).status()).isEqualTo(DENIED); assertThat(host.entity()).isEmpty(); closeClean(host);
    }

    @Test void requestedReadOnlyCannotSaveProgrammaticChanges() {
        var original = fixture(); var host = host(new AtomicInteger());
        assertThat(open(host, original.getId(), Map.of("readOnly", true)).status()).isEqualTo(OPENED); ui.add(host);
        assertThat(host.isReadOnly()).isTrue(); name(host).setValue("Must not persist");
        assertThat(host.save()).isInstanceOf(FormSaveResult.Failure.class);
        assertThat(access.detail(Nomenclature.class, original.getId()).orElseThrow().getName()).isEqualTo(original.getName());
        var outcomes = new ArrayList<EmbeddedItemHost.Outcome>(); host.requestClose(outcomes::add); var question = question();
        ComponentUtil.fireEvent(question, new ConfirmDialog.ConfirmEvent(question, true));
        assertThat(outcomes.getFirst().status()).isEqualTo(CLOSED); host.dispose();
    }
}
