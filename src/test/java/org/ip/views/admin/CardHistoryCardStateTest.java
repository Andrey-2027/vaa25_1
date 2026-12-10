package org.ip.views.admin;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.textfield.TextField;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.Metamodel;
import org.ipro.crud.BaseEntity;
import org.ipro.form.DialogForm;
import org.ipro.form.FieldFactory;
import org.ipro.form.FormBinding;
import org.ipro.form.builtin.ItemForm;
import org.ipro.metadata.FieldMetadataInfo;
import org.ipro.metadata.ManagedEntityCatalog;
import org.ipro.telemetry.api.FieldAuditPolicy;
import org.ipro.telemetry.api.FieldHistory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Component regression: a history outcome cannot apply bindings or mutate its underlying card. */
class CardHistoryCardStateTest {
    static class Document extends BaseEntity { String title="saved"; }
    @SuppressWarnings("unchecked") private static <T> ObjectProvider<T> provider(T value){
        ObjectProvider<T> result=mock(ObjectProvider.class);when(result.getIfAvailable()).thenReturn(value);when(result.getObject()).thenReturn(value);return result;
    }
    @AfterEach void clear(){UI.setCurrent(null);SecurityContextHolder.clearContext();}

    @ParameterizedTest
    @CsvSource({"false,empty","true,empty","false,error","true,error","false,denied","true,denied"})
    void closingHistoryPreservesDirtyInvalidCardAndItsParent(boolean modal,String outcome){
        var ui=new UI();UI.setCurrent(ui);
        ui.getInternals().setSession(mock(com.vaadin.flow.server.VaadinSession.class,RETURNS_DEEP_STUBS));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        var field=new TextField("Title");var info=mock(FieldMetadataInfo.class);when(info.getName()).thenReturn("title");
        var card=new ItemForm<Document>(Document.class,List.of(),mock(FieldFactory.class)){
            @Override public Document getEntity(){throw new AssertionError("History must not apply bindings");}
        };
        card.getBindingRegistry().add(new FormBinding(info,field,e->((Document)e).title,(e,v)->((Document)e).title=(String)v,
                field::getValue,v->field.setValue((String)v),v->v==null,field::setReadOnly));
        card.add(field);var entity=new Document();entity.setId(17L);card.setEntity(entity);
        var writes=new AtomicInteger();card.setOnSave(writes::incrementAndGet);card.setOnWrite(writes::incrementAndGet);
        var parent=new DialogForm<Void>("Original card");
        if(modal){parent.add(card);parent.open();}else ui.add(card);
        var originalParent=card.getParent();
        field.setValue("unsaved invalid draft");field.setInvalid(true);assertThat(card.isDirty()).isTrue();
        var history=mock(FieldHistory.class);
        if(!outcome.equals("empty")){
            RuntimeException failure=outcome.equals("denied")?new org.springframework.security.access.AccessDeniedException("denied"):new IllegalStateException("private SQL");
            when(history.range(anyString(),anyString())).thenThrow(failure);when(history.fetch(any(),any())).thenThrow(failure);
        }
        var catalog=mock(ManagedEntityCatalog.class);when(catalog.managedEntityClasses()).thenReturn(Set.of(Document.class));
        var factory=mock(EntityManagerFactory.class);var metamodel=mock(Metamodel.class);when(factory.getMetamodel()).thenReturn(metamodel);when(metamodel.getEntities()).thenReturn(Set.of());
        var policy=mock(FieldAuditPolicy.class);when(policy.captures(Document.class)).thenReturn(true);
        var opener=new CardHistoryOpener(catalog,factory,provider(history),provider(policy),provider(null),provider(null),mock(TracePanel.ContextFactory.class),5);
        var dialog=opener.createDialog(Document.class,17L);dialog.open();
        var workspace=(HistoryWorkspace)dialog.getChildren().filter(HistoryWorkspace.class::isInstance).findFirst().orElseThrow();
        if(!outcome.equals("empty"))assertThat(workspace.lane().statusText()).contains(outcome.equals("denied")?"Недостаточно прав":"Не удалось загрузить");
        ((Button)dialog.getFooter().getElement().getChildren().findFirst().orElseThrow().getComponent().orElseThrow()).click();
        assertThat(dialog.isOpened()).isFalse();if(modal)assertThat(parent.isOpened()).isTrue();
        assertThat(card.getParent()).isEqualTo(originalParent);
        assertThat(field.getValue()).isEqualTo("unsaved invalid draft");assertThat(field.isInvalid()).isTrue();assertThat(card.isDirty()).isTrue();
        assertThat(entity.title).isEqualTo("saved");assertThat(writes).hasValue(0);
        java.lang.ref.Reference.reachabilityFence(ui);
    }
}
