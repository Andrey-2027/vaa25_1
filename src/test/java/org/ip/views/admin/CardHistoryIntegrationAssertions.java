package org.ip.views.admin;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.Query;
import jakarta.persistence.EntityManagerFactory;
import org.ipro.form.CommandBar;
import org.ipro.form.DialogForm;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormBinding;
import org.ipro.form.action.ActionId;
import org.ipro.form.builtin.ItemForm;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.metadata.EntityMetadataInfo;
import org.ipro.metadata.FieldMetadataInfo;
import org.ipro.metadata.ManagedEntityCatalog;
import org.ipro.register.RegisterRegistry;
import org.ipro.telemetry.api.FieldAuditPolicy;
import org.ipro.telemetry.core.FieldAuditBridge;
import org.ipro.telemetry.core.FieldAuditQueryService;
import org.ipro.telemetry.core.OperationJournalService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Shared assertions run against the very database in which each caller committed its business command. */
public final class CardHistoryIntegrationAssertions {
    private CardHistoryIntegrationAssertions() { }
    @SuppressWarnings("unchecked") private static <T> ObjectProvider<T> provider(T value){
        ObjectProvider<T> result=mock(ObjectProvider.class);
        when(result.getIfAvailable()).thenReturn(value);when(result.getObject()).thenReturn(value);return result;
    }

    public static <T extends IdentifiableEntity<Long>> void verify(EntityManagerFactory factory,JdbcTemplate jdbc,
            RegisterRegistry registers,Class<T> formType,T retained,Class<?> historyType,Long historyId,long events) {
        var oldSecurity=SecurityContextHolder.getContext();var oldUi=UI.getCurrent();
        var ui=new UI();UI.setCurrent(ui);
        ui.getInternals().setSession(mock(com.vaadin.flow.server.VaadinSession.class,RETURNS_DEEP_STUBS));
        var admin=SecurityContextHolder.createEmptyContext();admin.setAuthentication(new UsernamePasswordAuthenticationToken(
                "history-integration-admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(admin);
        try {
            final String product;
            try(var connection=jdbc.getDataSource().getConnection()) {
                product=connection.getMetaData().getDatabaseProductName();
                if(product.equals("H2"))
                    org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                            new org.springframework.core.io.FileSystemResource("scripts/telemetry-history-search-h2.sql"));
            } catch(java.sql.SQLException failure){throw new AssertionError("Cannot prepare history test schema",failure);}
            var database=spy(new JdbcTemplate(jdbc.getDataSource()));
            var history=spy(new FieldAuditQueryService(database));
            var catalog=new ManagedEntityCatalog(factory);
            FieldAuditPolicy policy=FieldAuditBridge::captures;
            if(registers!=null)assertThat(policy.captures(historyType)).as("Command audit outside the listener whitelist").isFalse();
            var opener=spy(new CardHistoryOpener(catalog,factory,provider(history),provider(policy),provider(registers),
                    provider(new OperationJournalService(jdbc)),mock(TracePanel.ContextFactory.class),5));
            var opened=new AtomicReference<Dialog>();
            doAnswer(call->{var dialog=(Dialog)call.callRealMethod();opened.set(dialog);return dialog;})
                    .when(opener).createDialog(any(),any());
            assertThat(opener.supports(historyType)).isTrue();
            String table=historyType.getAnnotation(jakarta.persistence.Table.class).name();
            var before=jdbc.queryForMap("SELECT * FROM "+table+" WHERE id=?",historyId);
            for(boolean modal:List.of(false,true)) {
                var metadata=mock(EntityMetadataInfo.class);doReturn(formType).when(metadata).getEntityClass();
                when(metadata.getFormFields()).thenReturn(List.of());
                var card=new ItemForm<T>(metadata,mock(FieldFactory.class)){
                    @Override public T getEntity(){throw new AssertionError("History applied the card bindings");}
                };
                var applied=new AtomicInteger();var writes=new AtomicInteger();var draft=new TextField("Unsaved probe");
                var field=mock(FieldMetadataInfo.class);when(field.getName()).thenReturn("draftProbe");
                card.getBindingRegistry().add(new FormBinding(field,draft,e->"saved",(e,v)->applied.incrementAndGet(),
                        draft::getValue,v->draft.setValue((String)v),v->v==null,draft::setReadOnly));
                card.add(draft);card.setRecordHistoryOpener(()->opener);card.setEntity(retained);
                card.setOnSave(writes::incrementAndGet);card.setOnWrite(writes::incrementAndGet);card.withDefaultCommands();
                var parent=new DialogForm<Void>("Original card");var inline=new VerticalLayout();
                if(modal){parent.add(card);parent.open();}else{inline.add(card);ui.add(inline);}
                var originalParent=card.getParent();draft.setValue("unsaved");draft.setInvalid(true);
                assertThat(card.isDirty()).isTrue();
                var bar=CommandBar.forForm(card);assertThat(bar.command(ActionId.of("item.history")).isVisible()).isTrue();
                ReflectionTestUtils.invokeMethod(bar,"execute",ActionId.of("item.history"),false);
                var dialog=opened.get();assertThat(dialog).isNotNull();assertThat(dialog.isOpened()).isTrue();
                var workspace=(HistoryWorkspace)dialog.getChildren().filter(HistoryWorkspace.class::isInstance).findFirst().orElseThrow();
                var lane=workspace.lane();var filter=lane.adapter().filter();
                assertThat(filter.entity()).isEqualTo(historyType.getSimpleName());assertThat(filter.entityId()).isEqualTo(historyId.toString());
                assertThat(filter.from()).isNull();assertThat(filter.to()).isNull();
                assertThat(lane.grid().getDataProvider().size(new Query<>())).isEqualTo(Math.toIntExact(events));
                var rows=lane.grid().getDataProvider().fetch(new Query<>(0,50,List.of(),null,null)).toList();
                assertThat(rows).hasSize(Math.toIntExact(events)).allSatisfy(row->{
                    assertThat(row.entity()).isEqualTo(historyType.getSimpleName());assertThat(row.entityId()).isEqualTo(historyId.toString());
                });
                var selected=lane.grid().asSingleSelect().getValue();
                if(events==0){assertThat(selected).isNull();assertThat(lane.position().savedDetails()).isNull();}
                else {
                    assertThat(selected).isNotNull();
                    assertThat(lane.position().savedDetails().payload()).isEqualTo(jdbc.queryForObject(
                            "SELECT payload FROM entity_change_log WHERE id=?",String.class,selected.id()));
                }
                clearInvocations(history,database);
                SecurityContextHolder.clearContext();
                assertThatThrownBy(()->opener.open(historyType,historyId)).isInstanceOf(AccessDeniedException.class);
                verifyNoInteractions(history,database); // The opener rejects before the reader or JDBC.
                assertThatThrownBy(()->history.range(historyType.getSimpleName(),historyId.toString())).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->history.details(selected==null?1:selected.id())).isInstanceOf(AccessDeniedException.class);
                verifyNoInteractions(database); // Subsequent reader calls recheck the revoked role, too.
                SecurityContextHolder.setContext(admin);
                ((Button)dialog.getFooter().getElement().getChildren().findFirst().orElseThrow().getComponent().orElseThrow()).click();
                assertThat(dialog.isOpened()).isFalse();if(modal)assertThat(parent.isOpened()).isTrue();
                assertThat(card.getParent()).isEqualTo(originalParent);assertThat(card.peekEntity()).isSameAs(retained);
                assertThat(card.isDirty()).isTrue();assertThat(draft.isInvalid()).isTrue();assertThat(draft.getValue()).isEqualTo("unsaved");
                assertThat(applied).hasValue(0);assertThat(writes).hasValue(0);
                assertThat(jdbc.queryForMap("SELECT * FROM "+table+" WHERE id=?",historyId)).isEqualTo(before);
                assertThat(history.count(filter)).isEqualTo(events);
                System.out.printf("CARD_HISTORY_INTEGRATION product=%s form=%s owner=%s/%d host=%s events=%d noBindingOrSave=true deniedBeforeJdbc=true%n",
                        product,formType.getSimpleName(),historyType.getSimpleName(),historyId,modal?"dialog":"inline",events);
                parent.close();ui.remove(inline);
            }
        } finally {SecurityContextHolder.setContext(oldSecurity);UI.setCurrent(oldUi);java.lang.ref.Reference.reachabilityFence(ui);}
    }
}
