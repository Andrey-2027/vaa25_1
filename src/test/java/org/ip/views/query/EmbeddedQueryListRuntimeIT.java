package org.ip.views.query;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.tabs.TabSheet;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.server.*;
import jakarta.persistence.EntityManager;
import org.ip.config.DataInitializer;
import org.ip.model.*;
import org.ipro.form.builtin.ItemForm;
import org.ipro.form.registry.FormResolver;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.query.ui.listform.QueryLists;
import org.ipro.rls.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real declared query, RLS and card lifecycle, with UTR disabled. Fixtures are committed
 * because projection reads intentionally run in their own transaction. */
@SpringBootTest(properties = "app.utr.enabled=false")
class EmbeddedQueryListRuntimeIT {
    @MockitoBean DataInitializer initializer;
    @Autowired FormResolver forms;
    @Autowired AccessGrantRepository grants;
    @Autowired AccessService access;
    @Autowired EntityManager em;
    @Autowired org.ipro.data.EntityDataAccess data;
    @Autowired org.ipro.crud.MetadataDrivenAggregateSaveService aggregates;
    @Autowired PlatformTransactionManager transactions;
    private UI ui;

    @AfterEach void clear() {
        UI.setCurrent(null);
        VaadinSession.setCurrent(null);
        SecurityContextHolder.clearContext();
    }

    @Test void pilotIsLazyReusesItsFormAndBindsParentWithoutBypassingRlsOrRevocation() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "fq9-" + suffix;
        var fixture = fixture(suffix, user);
        login(user);
        attachUi();
        var card = forms.resolveItemForm(Workshop.class, null, null, Map.of());
        card.setEntity(fixture.first()); ui.add(card);
        var tabs = tree(card).filter(TabSheet.class::isInstance).map(TabSheet.class::cast).findFirst().orElseThrow();
        assertThat(tree(card).filter(QueryLists.Instance.class::isInstance)).isEmpty();
        tabs.setSelectedIndex(2);
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        var instance = query(card);
        assertThat(instance.isAttached()).isTrue();
        assertThat(quantity(instance)).isEqualByComparingTo("5");
        assertThat(card.isDirty()).isFalse();
        tabs.setSelectedIndex(0); tabs.setSelectedIndex(2);
        assertThat(query(card)).isSameAs(instance);
        instance.form().panel().resetFilters();
        assertThat(quantity(instance)).isEqualByComparingTo("5");

        card.setEntity(fixture.second());
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        assertThat(instance.getParent()).isEmpty();
        var rebound = query(card);
        assertThat(rebound).isNotSameAs(instance);
        assertThat(quantity(rebound)).isEqualByComparingTo("7");
        assertThat(card.isDirty()).isFalse();

        RlsTestFixture.callAsSuperuser(grants, () -> {
            var entityGrants = grants.findBySubjectTypeAndSubjectKeyAndDimension(AccessGrant.SubjectType.USER,
                    user, "ENTITY:" + Nomenclature.class.getName());
            grants.deleteAll(entityGrants); grants.flush(); return null;
        });
        assertThatThrownBy(() -> quantity(rebound)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        card.setEntity(fixture.second());
        assertThat(rebound.getParent()).isEmpty();
        assertThat(tree(card).filter(QueryLists.Instance.class::isInstance)).isEmpty();
    }

    @Test void workshopListDetailReusesBothListsWhenTheCurrentRowChanges() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "fq10-" + suffix;
        var fixture = fixture(suffix, user);
        RlsTestFixture.callAsSuperuser(grants, () -> {
            // More than one allowed journal: the detail must not wait for a journal picker.
            grant(user, "JOURNAL", journal("E" + suffix).getId()); return null;
        });
        login(user); attachUi();
        assertThat(access.getReadableIds("JOURNAL", user)).hasSize(2).contains(fixture.journal());
        org.ipro.form.builtin.ListForm<Workshop, Long> master = forms.resolveListForm(Workshop.class, null, Map.of());
        ui.add(master); flush();
        assertThat(tree(master).filter(QueryLists.Instance.class::isInstance)).isEmpty();
        master.getGrid().select(fixture.first()); flush();
        var detailTabs = tree(master).filter(TabSheet.class::isInstance).map(TabSheet.class::cast).findFirst().orElseThrow();
        var incoming = tree(master).filter(org.ipro.form.builtin.ListForm.class::isInstance)
                .map(org.ipro.form.builtin.ListForm.class::cast).filter(form -> form != master).findFirst().orElseThrow();
        assertThat(incoming.getOpeningContextFilters()).containsEntry("receivingWorkshop", fixture.first());
        var direct = data.list(ReceivingDocument.class,
                (root, criteria, cb) -> cb.equal(root.get("receivingWorkshop").get("id"), fixture.first().getId()),
                org.springframework.data.domain.PageRequest.of(0, 50));
        System.out.println("FQ10 canonical baseline IDs=" + direct.getContent().stream().map(ReceivingDocument::getId).toList()
                + "; total=" + direct.getTotalElements());
        assertThat(direct.getTotalElements()).isEqualTo(2);
        var incomingRows = incoming.getGrid().getDataProvider().fetch(new Query<>(0, 50, List.of(), null, null)).toList();
        var baseline = forms.resolveListForm(ReceivingDocument.class,
                org.ip.views.forms.ReceivingDocumentListFormConfig.WORKSHOP_DETAIL_INCOMING,
                Map.of("contextFilters", Map.of("receivingWorkshop", fixture.first())));
        ui.add(baseline); flush();
        var baselineRows = baseline.getGrid().getDataProvider().fetch(new Query<>(0, 50, List.of(), null, null)).toList();
        System.out.println("FQ10 ordinary embedded IDs=" + baselineRows.stream().map(IdentifiableEntity::getId).toList()
                + "; detail IDs=" + incomingRows.stream().map(row -> ((ReceivingDocument) row).getId()).toList());
        assertThat(incomingRows.stream().map(row -> ((ReceivingDocument) row).getId()).toList())
                .containsExactlyInAnyOrderElementsOf(baselineRows.stream().map(IdentifiableEntity::getId).toList());
        ui.remove(baseline);
        assertThat(incomingRows.stream().map(row -> ((ReceivingDocument) row).getId()).distinct().toList())
                .containsExactlyInAnyOrderElementsOf(direct.getContent().stream().map(ReceivingDocument::getId).distinct().toList());
        assertThat(incoming.getGrid().getDataProvider().size(new Query<>())).isEqualTo(2);
        assertThat(incomingRows).allSatisfy(row -> {
            var doc = (ReceivingDocument) row;
            assertThat(doc.getJournal().getId()).isEqualTo(fixture.journal());
            assertThat(doc.getReceivingWorkshop().getId()).isEqualTo(fixture.first().getId());
        });
        assertThat(tree(master).filter(QueryLists.Instance.class::isInstance)).isEmpty();
        detailTabs.setSelectedIndex(1); flush(); var query = query(master);
        assertThat(quantity(query)).isEqualByComparingTo("5");
        master.getGrid().select(fixture.second()); flush();
        assertThat(query(master)).isSameAs(query);
        assertThat(quantity(query)).isEqualByComparingTo("7");
        assertThat(incoming.getOpeningContextFilters()).containsEntry("receivingWorkshop", fixture.second());
        assertThat(incoming.getGrid().getDataProvider().fetch(new Query<>(0, 50, List.of(), null, null)).count()).isEqualTo(1);
        assertThat(tree(master).filter(org.ipro.form.builtin.ListForm.class::isInstance).count()).isEqualTo(2);
        master.getGrid().deselectAll(); flush();
        assertThat(query.getParent()).isEmpty(); assertThat(incoming.getParent()).isEmpty();
    }

    private Fixture fixture(String suffix, String user) {
        var fixture = RlsTestFixture.callAsSuperuser(grants, () -> new TransactionTemplate(transactions).execute(status -> {
            var first = data.save(Workshop.class, new Workshop("F" + suffix, "First"));
            var second = data.save(Workshop.class, new Workshop("S" + suffix, "Second"));
            var allowed = journal("A" + suffix); var hidden = journal("H" + suffix);
            var unit = data.save(UnitOfMeasurement.class, new UnitOfMeasurement("U" + suffix, "Unit", "U" + suffix));
            var item = data.save(Nomenclature.class, new Nomenclature("N" + suffix, "Nomenclature " + suffix, unit));
            receipt("1", first, second, allowed, item, "2"); receipt("2", first, second, allowed, item, "3");
            receipt("3", first, second, hidden, item, "100"); receipt("4", second, first, allowed, item, "7");
            em.flush(); return new Fixture(first, second, allowed.getId());
        }));
        RlsTestFixture.grantC5EntityRead(grants, user, Workshop.class, ReceivingDocument.class,
                Nomenclature.class, Journal.class, UnitOfMeasurement.class, GridFormView.class);
        RlsTestFixture.callAsSuperuser(grants, () -> {
            grant(user, "JOURNAL", fixture.journal()); grant(user, "BRANCH", null); return null;
        });
        return fixture;
    }
    private void flush() { ui.getInternals().getStateTree().runExecutionsBeforeClientResponse(); }
    private record Fixture(Workshop first, Workshop second, Long journal) { }
    private Journal journal(String code) {
        var value = new Journal(); value.setCode(code); value.setName(code); return data.save(Journal.class, value);
    }
    private void receipt(String number, Workshop receiving, Workshop transferring, Journal journal,
                         Nomenclature nomenclature, String quantity) {
        var document = new ReceivingDocument(); document.setNumber(number); document.setDate(LocalDate.of(2026, 11, 21));
        document.setJournal(journal); document.setReceivingWorkshop(receiving); document.setTransferringWorkshop(transferring);
        var item = new ReceivingDocumentItem(nomenclature, new BigDecimal(quantity));
        aggregates.save(document, List.of(new org.ipro.crud.MetadataDrivenAggregateSaveService.SectionInput(
                ReceivingDocumentItem.class, List.of(item))), org.ipro.events.EventSource.SYSTEM);
    }
    private void grant(String user, String dimension, Long id) {
        var grant = new AccessGrant(); grant.setSubjectType(AccessGrant.SubjectType.USER); grant.setSubjectKey(user);
        grant.setDimension(dimension); grant.setDimensionValueId(id); grant.setCanRead(true); grants.saveAndFlush(grant);
    }
    private static void login(String user) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
    }
    private QueryLists.Instance query(Component card) {
        return tree(card).filter(QueryLists.Instance.class::isInstance).map(QueryLists.Instance.class::cast).findFirst().orElseThrow();
    }
    private BigDecimal quantity(QueryLists.Instance instance) {
        assertThat(instance.form().panel().phase()).as("%s", instance.form().panel().failure())
                .isEqualTo(org.ipro.query.ui.grid.QueryGridPanel.Phase.READY);
        return instance.form().panel().grid().orElseThrow().getGrid().getDataProvider().fetch(new Query<>())
                .map(row -> (BigDecimal) row.get("quantity")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
    private Stream<Component> tree(Component root) {
        Stream<Component> children = root instanceof TabSheet sheet
                ? java.util.stream.IntStream.range(0, sheet.getTabCount()).mapToObj(i -> sheet.getComponent(sheet.getTabAt(i)))
                : root.getChildren();
        return Stream.concat(Stream.of(root), children.flatMap(this::tree));
    }
    private void attachUi() {
        var session = mock(VaadinSession.class);
        when(session.getService()).thenReturn(mock(VaadinService.class, RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        when(session.getState()).thenReturn(VaadinSessionState.OPEN);
        when(session.hasLock()).thenReturn(true); when(session.getLockInstance()).thenReturn(new ReentrantLock());
        Map<Class<?>, Object> attributes = new HashMap<>();
        when(session.getAttribute(any(Class.class))).thenAnswer(call -> attributes.get(call.getArgument(0)));
        doAnswer(call -> { attributes.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(session).setAttribute(any(Class.class), any());
        when(session.getResourceRegistry()).thenReturn(new StreamResourceRegistry(session));
        ui = new UI(); ui.getInternals().setSession(session); UI.setCurrent(ui); VaadinSession.setCurrent(session);
    }
}
