package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.data.provider.Query;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.ipro.telemetry.model.OperationLogEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

class SessionTracesPanelTest {
    private static final Instant NOW=Instant.parse("2026-12-13T10:00:00Z");
    private final JournalSearchService search=mock(JournalSearchService.class);
    private final OperationJournal operations=mock(OperationJournal.class);
    private final SessionTraceTarget target=new SessionTraceTarget(UUID.randomUUID(),UUID.randomUUID(),"alice","pc",NOW.minusSeconds(600));
    private final Clock clock=Clock.fixed(NOW,ZoneOffset.UTC);
    private UI ui;
    @BeforeEach void setup() {
        var context=SecurityContextHolder.createEmptyContext(); context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context); ui=new UI();
        var session=mock(com.vaadin.flow.server.VaadinSession.class); when(session.hasLock()).thenReturn(true);
        when(session.getState()).thenReturn(com.vaadin.flow.server.VaadinSessionState.OPEN);
        when(session.getResourceRegistry()).thenReturn(new com.vaadin.flow.server.StreamResourceRegistry(session));
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class,RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        ui.getInternals().setSession(session); UI.setCurrent(ui); com.vaadin.flow.server.VaadinSession.setCurrent(session);
        when(search.search(any(),any())).thenAnswer(call -> new PageImpl<>(List.of(),call.getArgument(1),0));
    }
    @AfterEach void cleanup() { UI.setCurrent(null); com.vaadin.flow.server.VaadinSession.setCurrent(null); SecurityContextHolder.clearContext(); }
    private SessionTracesPanel panel() {
        UI.setCurrent(ui);
        var value=new SessionTracesPanel(target,mock(JournalQueryService.class),search,null,operations,5,
                new DiagnosticsState(Clock.fixed(NOW.minusSeconds(30),ZoneOffset.UTC)).period(),() -> {},() -> {},clock);
        UI.setCurrent(ui); ui.add(value); value.active(true); return value;
    }
    @Test void refreshPreservesSelectionSortFiltersAndViewportWithoutOpeningPayload() {
        var panel=panel(); var traces=(TracePanel)ReflectionTestUtils.getField(panel,"traces");
        var master=master(traces); var item=new OperationLogEntity(); ReflectionTestUtils.setField(item,"id",7L);
        item.setOperation("selected"); item.setStartedAt(NOW.minusSeconds(10)); item.setSessionId(target.sessionKey().toString());
        master.getGrid().select(item); doAnswer(call -> new PageImpl<>(List.of(item),call.getArgument(1),1)).when(search).search(any(),any());
        var state=(DiagnosticsState)ReflectionTestUtils.getField(panel,"state");
        var position=new DiagnosticsState.Viewport(12,420,150); state.viewport(DiagnosticsState.ListId.TRACE,position);
        panel.refreshAutomatically();
        assertThat(master.getGrid().asSingleSelect().getValue()).isSameAs(item);
        assertThat(state.trace().selectedId()).isEqualTo(7L); assertThat(state.trace().viewport()).isEqualTo(position);
        assertThat(state.period().to()).isEqualTo(NOW); assertThat(master.getGrid().getSortOrder()).hasSize(1);
        verifyNoInteractions(operations);
    }
    @Test void inactivePausedDetachedAndOpenDetailsDoNotRefreshOrChangeTheSharedPollInterval() {
        var panel=panel(); int poll=UI.getCurrent().getPollInterval(); var traces=(TracePanel)ReflectionTestUtils.getField(panel,"traces");
        var old=(Instant)ReflectionTestUtils.getField(traces,"periodTo");
        panel.active(false); panel.refreshAutomatically(); assertThat(ReflectionTestUtils.getField(traces,"periodTo")).isEqualTo(old);
        panel.active(true); var auto=walk(panel).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow();
        auto.setValue(false); panel.refreshAutomatically(); assertThat(ReflectionTestUtils.getField(traces,"periodTo")).isEqualTo(old);
        auto.setValue(true); ReflectionTestUtils.setField(traces,"detailsOpen",true); panel.refreshAutomatically();
        assertThat(ReflectionTestUtils.getField(traces,"periodTo")).isEqualTo(old);
        ReflectionTestUtils.setField(traces,"detailsOpen",false); UI.getCurrent().remove(panel); panel.active(true); panel.refreshAutomatically();
        assertThat(ReflectionTestUtils.getField(traces,"periodTo")).isEqualTo(old); assertThat(UI.getCurrent().getPollInterval()).isEqualTo(poll);
    }
    @Test void roleLossStopsAutomaticRefreshAndCustomPeriodNeverExpands() {
        var panel=panel(); var state=(DiagnosticsState)ReflectionTestUtils.getField(panel,"state");
        var custom=DiagnosticsState.Period.capture(DiagnosticsState.Preset.CUSTOM,LocalDate.of(2026,12,10),LocalDate.of(2026,12,11),clock);
        state.period(custom); panel.refreshAutomatically(); assertThat(state.period()).isEqualTo(custom);
        SecurityContextHolder.clearContext(); panel.refreshAutomatically();
        assertThat(walk(panel).filter(Checkbox.class::isInstance).map(Checkbox.class::cast)).allMatch(checkbox -> !checkbox.getValue());
    }
    @Test void exactSessionPredicateExcludesAnotherLoginOfTheSameUserAndOtherEventTypes() {
        var source=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:trace_ui_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        var registry=new org.hibernate.boot.registry.StandardServiceRegistryBuilder().applySettings(Map.of("hibernate.connection.datasource",source,"hibernate.hbm2ddl.auto","create-drop")).build();
        try (var factory=new org.hibernate.boot.MetadataSources(registry).addAnnotatedClass(OperationLogEntity.class).buildMetadata().buildSessionFactory();
             var em=factory.createEntityManager()) {
            em.getTransaction().begin();
            for (int i=0;i<3;i++) {
                var row=new OperationLogEntity(); row.setEventType(i==2?org.ipro.telemetry.api.EventType.ACTION:org.ipro.telemetry.api.EventType.TRACE); row.setLevel("INFO"); row.setStartedAt(NOW.minusSeconds(1));
                row.setSessionId(i==1?UUID.randomUUID().toString():target.sessionKey().toString()); row.setUserId("alice"); row.setOperation("case-"+i); em.persist(row);
            }
            em.getTransaction().commit();
            doAnswer(call -> {
                org.springframework.data.jpa.domain.Specification<OperationLogEntity> filter=call.getArgument(0);
                var cb=em.getCriteriaBuilder(); var query=cb.createQuery(OperationLogEntity.class); var root=query.from(OperationLogEntity.class);
                query.where(filter.toPredicate(root,query,cb)); var rows=em.createQuery(query).getResultList();
                return new PageImpl<>(rows,call.getArgument(1),rows.size());
            }).when(search).search(any(),any());
            var panel=panel(); var traces=(TracePanel)ReflectionTestUtils.getField(panel,"traces");
            assertThat(master(traces).getGrid().getDataProvider().fetch(new Query<>(0,20,List.of(),null,null))).isEmpty();
            panel.refreshAutomatically();
            var rows=master(traces).getGrid().getDataProvider().fetch(new Query<>(0,20,List.of(),null,null)).toList();
            assertThat(rows).extracting(OperationLogEntity::getOperation).containsExactly("case-0");
        }
    }
    @SuppressWarnings("unchecked") private org.ipro.filtergrid.jpa.JpaFilterGrid<OperationLogEntity> master(TracePanel traces) {
        return (org.ipro.filtergrid.jpa.JpaFilterGrid<OperationLogEntity>)ReflectionTestUtils.getField(traces,"master");
    }
    private static Stream<Component> walk(Component component) { return Stream.concat(Stream.of(component),component.getChildren().flatMap(SessionTracesPanelTest::walk)); }
}
