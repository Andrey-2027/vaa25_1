package org.ip.views.admin;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentUtil;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.server.StreamResourceRegistry;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.VaadinSessionState;
import org.ipro.form.DialogForm;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.OperationJournal.Details;
import org.ipro.telemetry.api.OperationJournal.Event;
import org.ipro.telemetry.api.OperationJournal.Key;
import org.ipro.telemetry.api.OperationJournal.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class OperationDetailsViewTest {
    private static final String PAYLOAD="""
            {"schemaVersion":2,"operationId":"op","traceId":"trace","instanceId":"instance","runId":"run","build":"build",
             "name":"save:Nomenclature","user":"admin","startedAt":"2026-11-29T08:00:00Z","spanId":"root",
             "startMs":0,"durationMs":100,"selfMs":80,"sqlCount":0,"sqlTotalMs":0,"sqlMaxMs":0,
             "ownSqlCount":0,"ownSqlTotalMs":0,"ownSqlMaxMs":0,"complete":true,
             "context":{"entity":"Nomenclature","entityId":"17"},"entityData":{"name":"***"},
             "children":[{"spanId":"child","parentSpanId":"root","name":"Nested.read","startMs":10,"durationMs":20,
             "selfMs":20,"sqlCount":0,"sqlTotalMs":0,"sqlMaxMs":0,"ownSqlCount":0,"ownSqlTotalMs":0,"ownSqlMaxMs":0,"complete":true}]}
            """;
    private final Key key=new Key("op","instance","run",null);
    private final Row row=new Row(key,7,9,Instant.parse("2026-11-29T08:00:00Z"),"ACTION","admin","save:Nomenclature",
            "Nomenclature","17",100.0,0,0.0,OperationJournal.Outcome.WARNING,false,60,"trace","code","build",null);
    private final OperationJournal journal=mock(OperationJournal.class);
    private UI ui;
    private static Event event(long id){return new Event(id,"ERROR","ERROR",Instant.parse("2026-11-29T08:00:01Z"),
            "save:Nomenclature","admin","trace","code","case","Ошибка события "+id);}
    private Details details(String payload){return new Details(row,payload==null?null:9L,payload,
            new PageImpl<>(List.of(event(9)),PageRequest.of(0,50),60));}
    @BeforeEach void ui(){
        var session=mock(VaadinSession.class);when(session.hasLock()).thenReturn(true);
        when(session.getState()).thenReturn(VaadinSessionState.OPEN);
        when(session.getService()).thenReturn(mock(com.vaadin.flow.server.VaadinService.class,RETURNS_DEEP_STUBS));
        when(session.getConfiguration()).thenReturn(mock(com.vaadin.flow.function.DeploymentConfiguration.class));
        when(session.getResourceRegistry()).thenReturn(new StreamResourceRegistry(session));
        ui=new UI();ui.getInternals().setSession(session);VaadinSession.setCurrent(session);UI.setCurrent(ui);
    }
    @AfterEach void clear(){UI.setCurrent(null);VaadinSession.setCurrent(null);ui=null;}
    @Test void metadataAndRawJsonDescribeTheSavedSourceWithoutChangingIt(){
        var view=new OperationDetailsView(details(PAYLOAD),journal,7,9);
        assertThat(view).isInstanceOf(DialogForm.class);
        assertThat(spans(view)).anyMatch(s->s.contains("Предупреждение")&&s.contains("29.11.2026 11:00:00.000"));
        assertThat(spans(view)).anyMatch(s->s.contains("Основное событие: №7")&&s.contains("Источник payload: №9")
                &&s.contains("runId: run")&&s.contains("Сборка: build"));
        assertThat(areas(view)).anyMatch(t->t.getLabel().equals("Исходный JSON")&&t.getValue().equals(PAYLOAD));
        assertThat(areas(view)).anyMatch(t->t.getLabel().contains("снимки")&&t.getValue().contains("***")&&t.getValue().contains("17"));
        assertThat(view.tabs().getChildren().count()).isEqualTo(5);
        verifyNoInteractions(journal);
    }
    @Test void explanationsAreCollapsedAndRecordLabelsExplainMaskingWithoutLosingRawJson() {
        var view=new OperationDetailsView(details(PAYLOAD),journal,7,9);
        var explanation=walk(view).filter(com.vaadin.flow.component.details.Details.class::isInstance)
                .map(com.vaadin.flow.component.details.Details.class::cast).filter(d->d.getSummaryText().equals("Пояснения операции")).findFirst().orElseThrow();
        assertThat(explanation.isOpened()).isFalse();explanation.setOpened(true);
        assertThat(view.tabs().isVisible()).isFalse();
        assertThat(areas(view)).anyMatch(t->t.getLabel().equals("Наблюдения, возможные причины и проверки")&&t.getValue().contains("Наблюдение:")&&t.isReadOnly());
        assertThat(areas(view)).anyMatch(t->t.getLabel().contains("снимки")&&t.getValue().contains("Идентификатор записи [entityId]: 17")
                &&t.getValue().contains("маскированы")&&t.getValue().contains("Техническое имя: save:Nomenclature"));
        assertThat(areas(view)).anyMatch(t->t.getLabel().equals("Исходный JSON")&&t.getValue().equals(PAYLOAD));
        var selected=view.payloadView().tree().asSingleSelect().getValue();
        explanation.setOpened(false);assertThat(view.tabs().isVisible()).isTrue();
        assertThat(view.payloadView().tree().asSingleSelect().getValue()).isSameAs(selected);
        verifyNoInteractions(journal);
    }
    @Test void traceActionsKeepTheSameSnapshotSelectionAndExportSource(){
        var query=mock(org.ipro.telemetry.core.JournalQueryService.class);var trace=mock(org.ipro.telemetry.api.TraceService.class);
        when(query.tracePayloadById(9)).thenReturn(PAYLOAD);
        var view=new OperationDetailsView(details(PAYLOAD),journal,7,9);
        view.attachTraceActions(TracePanel.actionsContext(query,trace),9L);
        var selected=view.payloadView().root().children().getFirst();view.payloadView().tree().select(selected);
        button(view.getFooterStart(),"Трассировка и файлы").click();assertThat(view.tabs().isVisible()).isFalse();
        button(view.getFooterStart(),"Вернуться к операции").click();assertThat(view.tabs().isVisible()).isTrue();
        assertThat(view.payloadView().tree().asSingleSelect().getValue()).isSameAs(selected);
        assertThat(walk(view).filter(com.vaadin.flow.component.html.Anchor.class::isInstance)).hasSize(2);
        verify(query).tracePayloadById(9);verify(query,never()).tracePayloadById(7);
        assertThat(areas(view)).anyMatch(t->t.getLabel().equals("Исходный JSON")&&t.getValue().equals(PAYLOAD));
    }
    @Test void configuredThresholdIsPassedFromJournalAndPreservedForTheOperation() {
        String payload=OperationVerdictTest.statements(6,"select id from t").toString();
        when(journal.details(eq(key),any())).thenReturn(Optional.of(details(payload)));
        var panel=new JournalPanel(journal);panel.setN1Threshold(7);panel.grid().select(row);
        button(panel,"Подробности").click();
        UI.getCurrent().getInternals().getStateTree().runExecutionsBeforeClientResponse();
        var opened=walk(UI.getCurrent()).filter(OperationDetailsView.class::isInstance).map(OperationDetailsView.class::cast).findFirst().orElseThrow();
        assertThat(areas(opened)).anyMatch(t->t.getLabel().startsWith("Наблюдения")&&t.getValue().contains("порог сравнения: 7")&&!t.getValue().contains("Возможен N+1"));
    }
    @Test void tabsMaximizeAndInspectorExpansionKeepTheSameTreeSelection(){
        var view=new OperationDetailsView(details(PAYLOAD),journal,7,9);view.open();
        var tree=view.payloadView();var selected=tree.root().children().getFirst();tree.tree().select(selected);
        tree.split().setSplitterPosition(67);tree.expandButton().click();
        view.tabs().setSelectedTab(tab(view,4));view.tabs().setSelectedTab(tab(view,2));view.tabs().setSelectedTab(tab(view,0));
        assertThat(view.payloadView()).isSameAs(tree);assertThat(tree.tree().asSingleSelect().getValue()).isSameAs(selected);
        assertThat(tree.expandButton().getText()).startsWith("Вернуть ");
        tree.expandButton().click();
        assertThat(tree.tree().asSingleSelect().getValue()).isSameAs(selected);
        assertThat(tree.split().getSplitterPosition()).isEqualTo(67);
        var height=view.getHeight();headerButton(view,"Развернуть").click();assertThat(view.isMaximized()).isTrue();
        headerButton(view,"Восстановить").click();assertThat(view.getHeight()).isEqualTo(height);
        assertThat(tree.tree().asSingleSelect().getValue()).isSameAs(selected);verifyNoInteractions(journal);
    }
    @Test void missingPayloadStillOpensMetadataAndRelatedEvents(){
        when(journal.details(eq(key),any())).thenReturn(Optional.of(details(null)));
        var view=OperationDetailsView.openOperation(journal,row).orElseThrow();
        assertThat(view.isOpened()).isTrue();assertThat(view.payloadView()).isNull();
        assertThat(view.events().getListDataView().getItems().toList()).extracting(Event::id).containsExactly(9L);
        assertThat(spans(view)).anyMatch(s->s.contains("Подробный замер не сохранён"));
    }
    @Test void relatedPagingDoesNotRebuildTheSnapshotAndDeletionIsExplained(){
        var view=new OperationDetailsView(details(PAYLOAD),journal,7,9);var tree=view.payloadView();
        when(journal.details(eq(key),eq(PageRequest.of(1,50)))).thenReturn(Optional.of(new Details(row,9L,PAYLOAD,
                new PageImpl<>(List.of(event(59)),PageRequest.of(1,50),60))));
        button(view,"Далее").click();assertThat(view.events().getListDataView().getItems().toList()).extracting(Event::id).containsExactly(59L);
        assertThat(view.payloadView()).isSameAs(tree);
        when(journal.details(eq(key),eq(PageRequest.of(0,50)))).thenReturn(Optional.empty());
        button(view,"Назад").click();assertThat(spans(view)).anyMatch(s->s.contains("Операция удалена из журнала"));
        assertThat(view.payloadView()).isSameAs(tree);assertThat(button(view,"Далее").isEnabled()).isFalse();
    }
    @Test void eventEntryUsesTheSameCardAndTheRequestedSource(){
        when(journal.detailsForEvent(eq(9L),any())).thenReturn(Optional.of(details(PAYLOAD)));
        var panel=new TracePanel(mock(org.ipro.telemetry.core.JournalQueryService.class),mock(org.ipro.telemetry.core.JournalSearchService.class),null,journal);
        ReflectionTestUtils.invokeMethod(panel,"openTrace",9L);
        UI.getCurrent().getInternals().getStateTree().runExecutionsBeforeClientResponse();
        assertThat(walk(UI.getCurrent()).filter(OperationDetailsView.class::isInstance)).hasSize(1);
        verify(journal).detailsForEvent(eq(9L),any());
    }
    @Test void oldInvalidAndUnknownPayloadsKeepTheirOriginalJsonAndOpenSafely(){
        for(String payload:List.of("{bad", "{\"name\":\"old\",\"durationMs\":8,\"sqlCount\":2}",
                "{\"schemaVersion\":1,\"name\":\"legacy\",\"durationMs\":8,\"sqlCount\":2}",
                "{\"schemaVersion\":99,\"name\":\"future\"}")){
            var view=new OperationDetailsView(payload,1);
            assertThat(areas(view)).anyMatch(t->t.getLabel().equals("Исходный JSON")&&t.getValue().equals(payload));
            assertThat(view.payloadView()).isNotNull();
        }
    }
    @Test void escapeAndFooterCloseUsePlatformCancellation(){
        var view=new OperationDetailsView(PAYLOAD,9);var cancelled=new java.util.concurrent.atomic.AtomicInteger();
        view.onCancel(cancelled::incrementAndGet);view.open();
        ComponentUtil.fireEvent(view,new Dialog.DialogCloseActionEvent(view,true));
        assertThat(view.isOpened()).isFalse();assertThat(cancelled.get()).isEqualTo(1);
        view.open();view.getCancelButton().click();assertThat(view.isOpened()).isFalse();assertThat(cancelled.get()).isEqualTo(2);
        assertThat(view.isCloseOnOutsideClick()).isFalse();
    }
    @Test void queryOwnerNavigationRestoresTreeAndPreservesQueryAndRawPayload() throws Exception {
        String payload=OperationQueriesViewTest.l1().toString();
        var view=new OperationDetailsView(payload,9);
        var query=view.queriesView().rows().getFirst();
        view.payloadView().expandButton().click();view.payloadView().rawButton().click();
        view.tabs().setSelectedTab(tab(view,1));view.queriesView().grid().select(query);
        button(view.queriesView(),"К выполняющему узлу").click();
        assertThat(view.tabs().getSelectedIndex()).isZero();
        assertThat(view.payloadView().tree().asSingleSelect().getValue().label()).contains("Номенклатура");
        assertThat(view.payloadView().detail().getLabel()).isEqualTo("Подробности выбранного узла");
        assertThat(view.payloadView().expandButton().getText()).isEqualTo("Развернуть подробности");
        view.tabs().setSelectedTab(tab(view,1));
        assertThat(view.queriesView().grid().asSingleSelect().getValue()).isSameAs(query);
        assertThat(areas(view)).anyMatch(t->t.getLabel().equals("Исходный JSON")&&t.getValue().equals(payload));
        verifyNoInteractions(journal);
    }
    private static Tab tab(OperationDetailsView v,int n){return (Tab)v.tabs().getChildren().skip(n).findFirst().orElseThrow();}
    private static Button button(Component root,String text){return walk(root).filter(Button.class::isInstance).map(Button.class::cast).filter(b->text.equals(b.getText())).findFirst().orElseThrow();}
    private static Button headerButton(Dialog root,String label){return root.getHeader().getElement().getChildren()
            .map(com.vaadin.flow.dom.Element::getComponent).flatMap(Optional::stream).filter(Button.class::isInstance).map(Button.class::cast)
            .filter(b->label.equals(b.getElement().getAttribute("aria-label"))).findFirst().orElseThrow();}
    private static Stream<Component> walk(Component c){return Stream.concat(Stream.of(c),c.getChildren().flatMap(OperationDetailsViewTest::walk));}
    private static List<String> spans(Component c){return walk(c).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).toList();}
    private static List<TextArea> areas(Component c){return walk(c).filter(TextArea.class::isInstance).map(TextArea.class::cast).toList();}
}
