package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.StreamResourceRegistry;
import org.ipro.form.link.FormRoute;
import org.ipro.form.link.FormRouteCatalog;
import org.ipro.form.link.FormRouteOpener;
import org.ipro.form.link.OpenResult;
import org.ipro.form.link.PublishedFormRoute;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.OperationJournal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

class HistoryNavigationTest {
    private UI ui;
    private final OperationJournal operations=mock(OperationJournal.class);
    @BeforeEach void setup(){
        var session=mock(VaadinSession.class);when(session.hasLock()).thenReturn(true);
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class,RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        when(session.getResourceRegistry()).thenReturn(new StreamResourceRegistry(session));
        ui=new UI();ui.getInternals().setSession(session);VaadinSession.setCurrent(session);UI.setCurrent(ui);
    }
    @AfterEach void clear(){UI.setCurrent(null);VaadinSession.setCurrent(null);ui=null;}
    private static FieldHistory.Row event(String operation){return new FieldHistory.Row(1,Instant.EPOCH,"UPDATE","Document","17","admin","shared-trace",1,"OLD","Saved",2,true,operation,"instance","run");}
    @Test void exactKeyNeverFallsBackToSharedTrace(){
        var key=new OperationJournal.Key("op","instance","run",null);when(operations.details(eq(key),any())).thenReturn(Optional.empty());
        new HistoryNavigation(operations,null,null,0,null).operation(event("op"),()->{});
        verify(operations).details(eq(key),eq(PageRequest.of(0,50)));verifyNoMoreInteractions(operations);
    }
    @Test void legacyTraceShowsCandidatesWithoutAutomaticallyChoosingOne(){
        var key=new OperationJournal.Key("candidate","instance","run",null);
        var row=new OperationJournal.Row(key,7,9,Instant.EPOCH,"ACTION","admin","save:Document","Document","17",1.0,0,0.0,OperationJournal.Outcome.OK,false,1,"shared-trace",null,null,null);
        for(var candidates:List.of(List.<OperationJournal.Row>of(),List.of(row),List.of(row,row))){
            clearInvocations(operations);when(operations.search(any(),any())).thenReturn(new PageImpl<>(candidates));
            new HistoryNavigation(operations,null,null,0,null).operation(event(null),()->{});
            verify(operations,never()).details(any(),any());
        }
        var filter=org.mockito.ArgumentCaptor.forClass(OperationJournal.Filter.class);verify(operations).search(filter.capture(),eq(PageRequest.of(0,20)));
        assertThat(filter.getValue().traceId()).isEqualTo("shared-trace");assertThat(filter.getValue().from()).isNull();assertThat(filter.getValue().to()).isNull();
        verifyNoMoreInteractions(operations);
    }
    static class Document { }
    @Test void recordOpeningUsesPublishedRouteAndStandardNotFoundOutcome(){
        var catalog=mock(FormRouteCatalog.class);var opener=mock(FormRouteOpener.class);var published=mock(PublishedFormRoute.class);
        when(published.entityClass()).thenAnswer(c->Document.class);when(published.entityKey()).thenReturn("documents");when(catalog.all()).thenReturn(List.of(published));
        var route=FormRoute.record("documents",17);when(opener.open(route)).thenReturn(new OpenResult.NotFound(route));
        var navigation=new HistoryNavigation(operations,catalog,opener,0,null);
        assertThat(navigation.record(event(null))).contains("не найдена или недоступна");verify(opener).open(route);
        when(opener.open(route)).thenReturn(new OpenResult.Opened(route));assertThat(navigation.record(event(null))).isEmpty();
        when(catalog.all()).thenReturn(List.of());clearInvocations(opener);
        assertThat(navigation.record(event(null))).contains("нет однозначной");verifyNoInteractions(opener);
    }
}
