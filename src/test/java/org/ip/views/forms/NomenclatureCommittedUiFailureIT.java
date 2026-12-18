package org.ip.views.forms;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.textfield.TextField;
import org.ip.config.DataInitializer;
import org.ip.model.NomAttributeValue;
import org.ip.model.NomSklAttribute;
import org.ip.model.Nomenclature;
import org.ip.model.UnitOfMeasurement;
import org.ip.repository.UnitOfMeasurementRepository;
import org.ip.service.NomSklAttributeService;
import org.ipro.crud.EntityLookup;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.data.EntityDataAccess;
import org.ipro.events.EventSource;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormSaveHandler;
import org.ipro.form.FormSaveResult;
import org.ipro.form.builtin.ItemForm;
import org.ipro.metadata.MetadataResolver;
import org.ipro.rls.AccessGrantRepository;
import org.ipro.rls.RlsTestFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** No test transaction: the real aggregate proxy must commit before the SAVED reader fails. */
@SpringBootTest(classes = org.ip.Application.class)
class NomenclatureCommittedUiFailureIT {
    @MockitoBean DataInitializer initializer;
    @MockitoSpyBean NomSklAttributeService bindings;
    @Autowired EntityLookup lookup;
    @Autowired FieldFactory fields;
    @Autowired MetadataResolver metadata;
    @Autowired EntityDataAccess access;
    @Autowired MetadataDrivenAggregateSaveService aggregates;
    @Autowired AccessGrantRepository grants;
    @Autowired UnitOfMeasurementRepository units;
    @Autowired FormSaveHandler<org.ipro.identity.IdentifiableEntity<Long>> saves;
    private UI ui;

    @BeforeEach void setup() {
        ui = new UI(); UI.setCurrent(ui);
        var session = mock(com.vaadin.flow.server.VaadinSession.class, RETURNS_DEEP_STUBS);
        when(session.hasLock()).thenReturn(true); ui.getInternals().setSession(session);
        String actor = RlsTestFixture.authenticateAsSuperuser(grants);
        RlsTestFixture.grantC5EntityRead(grants, actor, Nomenclature.class, NomSklAttribute.class, UnitOfMeasurement.class);
    }
    @AfterEach void clear() { UI.setCurrent(null); SecurityContextHolder.clearContext(); }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void configureSave(NomenclatureItemForm form) { form.setSaveHandler((FormSaveHandler) saves); }

    @Test void realCommittedHeaderSurvivesNomenclatureSavedCallbackFailureAndRecoveryWithoutSecondWrite() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        var unit = units.save(new UnitOfMeasurement("u" + suffix, "Unit " + suffix, "U" + suffix));
        var original = aggregates.save(new Nomenclature("N" + suffix, "Before " + suffix, unit),
            List.of(MetadataDrivenAggregateSaveService.SectionInput.attached(NomAttributeValue.class, List.of())), EventSource.UI).aggregate();
        var form = new NomenclatureItemForm(bindings, lookup);
        form.buildDescription(metadata.resolve(Nomenclature.class), fields); form.setEntity(original); configureSave(form);
        ((TextField) form.getField("name")).setValue("Committed " + suffix);
        var originalVersion = original.getVersion();
        doThrow(new IllegalStateException("attributes read failed after commit"))
            .doCallRealMethod().when(bindings).findByNomenclature(any(Nomenclature.class));
        var result = form.save();
        assertThat(result).isInstanceOf(FormSaveResult.CommittedUiFailure.class);
        var failure = (FormSaveResult.CommittedUiFailure<Nomenclature>) result;
        assertThat(failure.committed()).isTrue(); assertThat(failure.success()).isFalse();
        assertThat(failure.phase()).isEqualTo(FormSaveResult.Phase.STATE_CALLBACK);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        // Independent canonical DETAIL sees the committed name and incremented version.
        var committed = access.detail(Nomenclature.class, original.getId()).orElseThrow();
        assertThat(committed.getName()).isEqualTo("Committed " + suffix);
        assertThat(committed.getVersion()).isGreaterThan(originalVersion);
        var version = committed.getVersion();
        assertThat(form.save()).isSameAs(result); assertThat(form.doSave()).isFalse();
        assertThat(access.detail(Nomenclature.class, original.getId()).orElseThrow().getVersion()).isEqualTo(version);
        assertThat(form.recoverPersistedState(committed).success()).isTrue();
        assertThat(form.isRecoveryRequired()).isFalse(); assertThat(form.isDirty()).isFalse();
        assertThat(form.save().success()).isTrue(); // Clean retry returns the prior complete outcome.
        assertThat(access.detail(Nomenclature.class, original.getId()).orElseThrow().getVersion()).isEqualTo(version);
        form.disposeOpening();
    }
}
