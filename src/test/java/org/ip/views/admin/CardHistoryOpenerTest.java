package org.ip.views.admin;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.Metamodel;
import org.ipro.metadata.ManagedEntityCatalog;
import org.ipro.register.RegisterRegistry;
import org.ipro.telemetry.api.FieldAuditPolicy;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.OperationJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import testsupport.history.HistorySectionFixtures;

class CardHistoryOpenerTest {
    static class Document { }
    static class Unsupported { }
    static class Unmapped { }
    static class Other { static class Document { } }
    private final FieldHistory history=mock(FieldHistory.class);
    private final FieldAuditPolicy policy=mock(FieldAuditPolicy.class);
    private final RegisterRegistry registers=mock(RegisterRegistry.class);
    private final ObjectProvider<FieldHistory> histories=provider(history);
    private final ObjectProvider<FieldAuditPolicy> policies=provider(policy);
    private final ObjectProvider<RegisterRegistry> registries=provider(registers);
    private final ObjectProvider<OperationJournal> operations=provider(mock(OperationJournal.class));
    @SuppressWarnings("unchecked") private static <T> ObjectProvider<T> provider(T value){
        ObjectProvider<T> result=mock(ObjectProvider.class);when(result.getIfAvailable()).thenReturn(value);when(result.getObject()).thenReturn(value);return result;
    }
    private CardHistoryOpener adapter(Set<Class<?>> types){
        var catalog=mock(ManagedEntityCatalog.class);when(catalog.managedEntityClasses()).thenReturn(types);
        var factory=mock(EntityManagerFactory.class);var metamodel=mock(Metamodel.class);
        when(factory.getMetamodel()).thenReturn(metamodel);when(metamodel.getEntities()).thenReturn(Set.of());
        return new CardHistoryOpener(catalog,factory,histories,policies,registries,operations,
                mock(TracePanel.ContextFactory.class),5);
    }
    private static void role(String role){SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken("user","unused",List.of(new SimpleGrantedAuthority(role))));}
    @AfterEach void clear(){SecurityContextHolder.clearContext();UI.setCurrent(null);}

    @Test void springPublishesTheOptionalSpiAndReusesTheTraceContextBoundary(){
        var catalog=mock(ManagedEntityCatalog.class);when(catalog.managedEntityClasses()).thenReturn(Set.of(Document.class));
        var factory=mock(EntityManagerFactory.class);var metamodel=mock(Metamodel.class);
        when(factory.getMetamodel()).thenReturn(metamodel);when(metamodel.getEntities()).thenReturn(Set.of());
        when(policy.captures(Document.class)).thenReturn(true);
        try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()){
            context.registerBean(ManagedEntityCatalog.class,()->catalog);context.registerBean(EntityManagerFactory.class,()->factory);
            context.registerBean(FieldHistory.class,()->history);context.registerBean(FieldAuditPolicy.class,()->policy);
            context.register(CardHistoryOpener.class,TracePanel.ContextFactory.class);context.refresh();
            assertThat(context.getBeanProvider(org.ipro.form.spi.RecordHistoryOpener.class).getIfAvailable())
                    .isSameAs(context.getBean(CardHistoryOpener.class));
            assertThat(context.getBean(CardHistoryOpener.class).supports(Document.class)).isTrue();
            assertThat(context.getBean(TracePanel.ContextFactory.class).create()).isNull();verifyNoInteractions(history);
        }
    }
    @Test void capabilityUsesOnlyMappedRootPolicyAndNeverQueriesHistory(){
        when(policy.captures(Document.class)).thenReturn(true);var adapter=adapter(Set.of(Document.class,Unsupported.class,HistorySectionFixtures.Early.class));
        assertThat(adapter.supports(Document.class)).isTrue();assertThat(adapter.supports(Unsupported.class)).isFalse();
        assertThat(adapter.supports(HistorySectionFixtures.Early.class)).isFalse();
        assertThat(adapter.supports(Unmapped.class)).isFalse();assertThat(adapter.supports(null)).isFalse();
        assertThat(adapter(Set.of(Document.class,Other.Document.class)).supports(Document.class)).isFalse();
        verifyNoInteractions(history);verify(policy,never()).captures(HistorySectionFixtures.Early.class);verify(policy,never()).captures(Unmapped.class);
    }
    @Test void actualCommandAuditedRegistersAreSupportedEvenOutsideTheListenerPolicy(){
        Set<Class<?>> types=Set.of(org.ip.model.NomenclaturePrice.class,org.ip.model.NomenclatureAccountingObject.class);
        var catalog=mock(ManagedEntityCatalog.class);when(catalog.managedEntityClasses()).thenReturn(types);
        var recorders=mock(org.ipro.register.RecorderTypeRegistry.class);
        when(recorders.findCode(any())).thenAnswer(call->Optional.of(((Class<?>)call.getArgument(0))
                .getAnnotation(org.ipro.register.RecorderType.class).value()));
        when(registries.getIfAvailable()).thenReturn(new RegisterRegistry(catalog,recorders));
        var adapter=adapter(types);for(var type:types)assertThat(adapter.supports(type)).as(type.getSimpleName()).isTrue();
        verifyNoInteractions(history);
    }
    @Test void disabledReaderHidesCapabilityWithoutConsultingPolicy(){
        when(histories.getIfAvailable()).thenReturn(null);assertThat(adapter(Set.of(Document.class)).supports(Document.class)).isFalse();
        verifyNoInteractions(policy,registers,history);
    }
    @Test void anonymousNonAdminAndRevokedAdminAreRejectedBeforeExtensionOrQueries(){
        var adapter=adapter(Set.of(Document.class));clearInvocations(histories,policies,registries,operations);
        assertThatThrownBy(()->adapter.open(Document.class,17L)).isInstanceOf(AccessDeniedException.class);
        role("ROLE_USER");assertThatThrownBy(()->adapter.createDialog(Document.class,17L)).isInstanceOf(AccessDeniedException.class);
        role("ROLE_ADMIN");when(policy.captures(Document.class)).thenReturn(true);assertThat(adapter.supports(Document.class)).isTrue();
        clearInvocations(histories,policies,registries,operations);SecurityContextHolder.clearContext();
        assertThatThrownBy(()->adapter.open(Document.class,17L)).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(histories,policies,registries,operations,history);
    }
    @Test void invalidOrUnsupportedKeysNeverReachTheReader(){
        role("ROLE_ADMIN");var adapter=adapter(Set.of(Document.class));when(policy.captures(Document.class)).thenReturn(true);
        for(Long id:new Long[]{null,0L,-1L})assertThatThrownBy(()->adapter.createDialog(Document.class,id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->adapter.createDialog(Unmapped.class,17L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->adapter.createDialog(null,17L)).isInstanceOf(IllegalArgumentException.class);verifyNoInteractions(history);
    }
    @Test void emptyRecordHasAnIndependentScopedLaneWithoutAFabricatedEventOrCardNavigation(){
        var ui=new UI();UI.setCurrent(ui);role("ROLE_ADMIN");when(policy.captures(Document.class)).thenReturn(true);
        var adapter=adapter(Set.of(Document.class));var first=adapter.createDialog(Document.class,17L);var second=adapter.createDialog(Document.class,18L);
        var workspace=(HistoryWorkspace)first.getChildren().filter(HistoryWorkspace.class::isInstance).findFirst().orElseThrow();
        var other=(HistoryWorkspace)second.getChildren().filter(HistoryWorkspace.class::isInstance).findFirst().orElseThrow();
        var filter=workspace.lane().adapter().filter();assertThat(filter.entity()).isEqualTo("Document");assertThat(filter.entityId()).isEqualTo("17");
        assertThat(filter.from()).isNull();assertThat(filter.to()).isNull();assertThat(filter.quickText()).isNull();
        assertThat(workspace.lane().grid().asSingleSelect().getValue()).isNull();assertThat(workspace.general().isVisible()).isFalse();
        assertThat(button(workspace.lane(),"Открыть запись").isVisible()).isFalse();assertThat(button(workspace,"← К списку изменений").isVisible()).isFalse();
        workspace.lane().adapter().setQuickSearchTerm("first only");assertThat(other.lane().adapter().filter().quickText()).isNull();
        assertThat(other.lane().adapter().filter().entityId()).isEqualTo("18");
        verify(history,never()).range(anyString(),anyString());verify(history,never()).details(anyLong());
        assertThat(first.isCloseOnOutsideClick()).isFalse();assertThat(first.isCloseOnEsc()).isTrue();assertThat(first.isModal()).isTrue();
        java.lang.ref.Reference.reachabilityFence(ui);
    }
    @Test void initialSelectionIsARealSavedEventAndUsesTheExistingDetailsRenderer(){
        var ui=new UI();UI.setCurrent(ui);role("ROLE_ADMIN");when(policy.captures(Document.class)).thenReturn(true);
        var row=new FieldHistory.Row(71,Instant.EPOCH,"UPDATE","Document","17","admin",null,1,"OLD","Saved",2,true);
        when(history.fetch(any(),any())).thenReturn(List.of(row));when(history.details(71)).thenReturn(Optional.of(new FieldHistory.Details(row,"{broken")));
        var dialog=adapter(Set.of(Document.class)).createDialog(Document.class,17L);
        var workspace=(HistoryWorkspace)dialog.getChildren().filter(HistoryWorkspace.class::isInstance).findFirst().orElseThrow();
        assertThat(workspace.lane().grid().asSingleSelect().getValue()).isEqualTo(row);
        assertThat(workspace.lane().position().savedDetails().payload()).isEqualTo("{broken");verify(history).details(71);
        var page=org.mockito.ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);verify(history).fetch(any(),page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(1);java.lang.ref.Reference.reachabilityFence(ui);
    }
    private static Button button(com.vaadin.flow.component.Component root,String label){
        if(root instanceof Button b&&b.getText().equals(label))return b;
        return root.getChildren().map(c->button(c,label)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }
}
