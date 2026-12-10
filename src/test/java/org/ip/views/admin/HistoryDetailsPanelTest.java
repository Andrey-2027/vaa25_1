package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.Instant;
import java.util.*;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.data.provider.Query;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistoryDetailsReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import testsupport.history.HistorySectionFixtures.Early;
import testsupport.history.HistorySectionFixtures.Late;
import testsupport.history.HistorySectionFixtures.Owner;

class HistoryDetailsPanelTest {
    @BeforeEach void ui(){UI.setCurrent(new UI());}
    @AfterEach void clear(){UI.setCurrent(null);}

    @Test void separateSectionTabsUseMetadataOrderAndKeepRetiredAndDuplicatePaths(){
        var panel=new HistoryDetailsPanel(labels());
        panel.show(saved("Owner","""
          [{"field":"Late","added":1,"removed":0,"changed":0,"rows":[{"id":1,"lineNumber":1,"name":"Поздняя","action":"INSERT","changes":[{"field":"qt","old":null,"new":"2"}]}]},
           {"field":"Early","added":0,"removed":0,"changed":1,"rows":[{"id":2,"lineNumber":1,"name":"Ранняя","action":"UPDATE","changes":[{"field":"qt","old":"1","new":"3"}]}]},
           {"field":"Removed","added":0,"removed":1,"changed":0,"rows":[]},
           {"field":"Early","added":1,"removed":0,"changed":0,"rows":[]}]
          """));
        assertThat(panel.sectionKeys()).containsExactly("fields","section:Early#1","section:Early#2","section:Late#1","section:Removed#1");
        assertThat(panel.selectedSection()).isEqualTo("section:Early#1");
        assertThat(rows(panel)).singleElement().satisfies(e->{assertThat(e.rowId()).isEqualTo("2");assertThat(e.line()).isEqualTo("1");assertThat(e.path()).isEqualTo("Early.qt");});
        panel.select("section:Late#1");assertThat(rows(panel)).singleElement().satisfies(e->assertThat(e.rowId()).isEqualTo("1"));
        assertThat(panel.currentGrid().getColumnByKey("path").isVisible()).isFalse();
        assertThat(find(panel,Checkbox.class).getFirst().isVisible()).isFalse();
    }

    @Test void standardFiltersAreAndedKeepHeadersAtZeroAndPersistIndependentlyAcrossEvents(){
        var panel=new HistoryDetailsPanel(new HistoryLabels());
        var event=saved("Owner","""
          [{"field":"name","old":"A","new":"B"},
           {"field":"Lines","added":0,"removed":0,"changed":2,"rows":[
             {"id":1,"lineNumber":1,"name":"Один","action":"UPDATE","changes":[{"field":"qt","old":"1","new":"2"},{"field":"text","old":"X","new":"Y"}]},
             {"id":2,"lineNumber":2,"name":"Два","action":"UPDATE","changes":[{"field":"qt","old":"2","new":"4"}]}]}]
          """);
        panel.show(event);panel.select("section:Lines#1");
        panel.filter("field").getTextField().setValue("qt");panel.filter("before").getTextField().setValue("1");
        assertThat(rows(panel)).hasSize(1);assertThat(panel.countText()).contains("полей: 1","строк: 1","фильтров: 2");
        panel.currentGrid().getColumnByKey("rowId").setVisible(true);
        panel.select("fields");panel.filter("field").getTextField().setValue("absent");
        assertThat(rows(panel)).isEmpty();assertThat(panel.currentGrid().getHeaderRows()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(panel.countText()).contains("совпадений нет");
        panel.show(event);assertThat(rows(panel)).isEmpty();
        panel.select("section:Lines#1");assertThat(rows(panel)).hasSize(1);
        assertThat(panel.filter("before").getTextField().getValue()).isEqualTo("1");
        assertThat(panel.currentGrid().getColumnByKey("rowId").isVisible()).isTrue();
        panel.show(saved("Owner","[{\"field\":\"comment\",\"old\":\"x\",\"new\":\"y\"}]"));
        assertThat(panel.selectedSection()).isEqualTo("fields");
        assertThat(panel.filter("field").getTextField().getValue()).isEqualTo("absent");
    }

    @Test void technicalColumnsDoNotRevealServiceFieldsAndExpansionRetainsSameGrid(){
        var panel=new HistoryDetailsPanel(new HistoryLabels());panel.show(saved("Owner","""
          [{"field":"name","old":"A","new":"B"},{"field":"version","old":"1","new":"2"}]
          """));
        assertThat(rows(panel)).extracting(HistoryDetailsPanel.Entry::path).containsExactly("name");
        panel.currentGrid().getColumnByKey("path").setVisible(true);
        assertThat(rows(panel)).hasSize(1);
        var services=find(panel,Checkbox.class);assertThat(services.getFirst().isVisible()).isTrue();services.getFirst().setValue(true);
        assertThat(rows(panel)).extracting(HistoryDetailsPanel.Entry::path).containsExactly("name","version");
        panel.filter("before").getTextField().setValue("1");var grid=panel.currentGrid();
        panel.setExpanded(true);panel.setExpanded(false);
        assertThat(panel.currentGrid()).isSameAs(grid);assertThat(rows(panel)).hasSize(1);
        assertThat(panel.currentGrid().getColumnByKey("path").isVisible()).isTrue();
        services.getFirst().setValue(false);assertThat(rows(panel)).isEmpty();
    }

    @Test void attributesUseOrdinaryColumnsAndUnavailableNamesFallBackToSavedIdentity(){
        var panel=new HistoryDetailsPanel(new HistoryLabels());
        panel.show(saved("Owner","[{\"field\":\"comment\",\"old\":\"A\",\"new\":\"B\"}]"));
        assertThat(panel.selectedSection()).isEqualTo("fields");
        panel.show(saved("Nomenclature","""
          [{"field":"NomAttributeValue","added":1,"removed":0,"changed":0,"rows":[
             {"id":12,"name":null,"lineNumber":null,"action":"INSERT","changes":[
                {"field":"attrType","oldValue":{"kind":"ABSENT"},"new":"Цвет"},
                {"field":"attrValue","oldValue":{"kind":"ABSENT"},"new":"Красный"}]}]}]
          """));
        assertThat(panel.selectedSection()).isEqualTo("section:NomAttributeValue#1");
        assertThat(panel.currentGrid().getColumnByKey("line").isVisible()).isFalse();
        assertThat(rows(panel)).hasSize(2).allSatisfy(e->assertThat(e.name()).contains("#12","наименование не записано"));
        assertThat(panel.currentGrid().getColumns()).extracting(c->c.getKey()).containsExactly("line","name","field","before","after","path","rowId");
        var columns=find(panel,com.vaadin.flow.component.menubar.MenuBar.class).getFirst();
        assertThat(columns.getItems().getFirst().getSubMenu().getItems()).extracting(item->item.getText())
            .containsExactly("Наименование","Поле","Было","Стало","Путь","ID строки");
    }

    @Test void savedCaptureAndReadLimitsRemainDifferentFromCellClipping(){
        var panel=new HistoryDetailsPanel(new HistoryLabels());panel.show(saved("Owner","""
          [{"field":"Lines","added":205,"removed":0,"changed":0,"totalRows":205,"storedRows":200,"omittedRows":5,
            "rows":[],"capture":{"added":205,"removed":0,"changed":0,"totalRows":205,"storedRows":200,"omittedRows":5,
             "rowsTruncated":true,"payloadTruncated":false,"omittedFields":0,"omittedSections":2}}]
          """));
        assertThat(panel.noticeText()).contains("Часть разделов не сохранена: 2");
        assertThat(panel.countText()).contains("полей: 0","строк: 0");
        String text="Длинный текст ".repeat(1000);
        var value=FieldHistoryDetailsReader.read(null,"[{\"field\":\"text\",\"new\":\""+text+"\"}]").fields().getFirst().after();
        assertThat(HistoryDetailsPanel.display(value)).isEqualTo(text);assertThat(value.truncated()).isFalse();
        var section=FieldHistoryDetailsReader.read(null,"[{\"field\":\"Lines\",\"added\":2,\"removed\":0,\"changed\":1}]").sections().getFirst();
        assertThat(section.rows().stored()).isNull();assertThat(section.rows().total()).isEqualTo(3);
    }

    @Test void valueStatesAndMaskedReferencesCannotExposeRawSecrets(){
        var details=FieldHistoryDetailsReader.read(null,"""
          [{"field":"masked","old":"private value","oldReference":{"id":"private-id","name":"private name"},"oldValue":{"kind":"MASKED"},
            "newReference":{"id":"22","loaded":false},"newValue":{"kind":"REFERENCE"}},
           {"field":"null","oldValue":{"kind":"NULL"},"newValue":{"kind":"ABSENT"}},
           {"field":"empty","old":"","newValue":{"kind":"UNAVAILABLE","reason":"NOT_RECORDED"}}]
          """);
        assertThat(HistoryDetailsPanel.display(details.fields().get(0).before())).isEqualTo("Скрыто маской");
        assertThat(HistoryDetailsPanel.display(details.fields().get(0).after())).contains("#22","представление не записано");
        assertThat(HistoryDetailsPanel.display(details.fields().get(1).before())).isEqualTo("Не задано");
        assertThat(HistoryDetailsPanel.display(details.fields().get(1).after())).isEqualTo("Не существовало");
        assertThat(HistoryDetailsPanel.display(details.fields().get(2).before())).isEqualTo("Пустая строка");
        assertThat(details.toString()).doesNotContain("private");
    }

    @Test void missingUnreadableUnsupportedAndBackendErrorsDoNotLeaveOldContent(){
        var history=mock(FieldHistory.class);var host=new HistoryPanel(history);var row=row("Owner");
        when(history.details(1)).thenReturn(Optional.of(saved("Owner","[{\"field\":\"name\",\"old\":\"private old\",\"new\":\"new\"}]")));
        host.openDetails(row);assertThat(host.inspector().messageText()).isEmpty();
        when(history.details(1)).thenThrow(new IllegalStateException("private SQL"));host.openDetails(row);
        assertThat(host.inspector().messageText()).contains("Не удалось").doesNotContain("private SQL");assertThat(host.inspector().sectionKeys()).isEmpty();
        doReturn(Optional.empty()).when(history).details(1);host.openDetails(row);assertThat(host.inspector().messageText()).contains("больше недоступно");
        var panel=host.inspector();panel.show(new FieldHistory.Details(new FieldHistory.Row(1,Instant.EPOCH,"UPDATE","Owner","1",null,null,0,null,null,999,true),"[]"));
        assertThat(panel.messageText()).contains("Версия");panel.show(saved("Owner","{"));assertThat(panel.messageText()).contains("не читаются");
        panel.show(saved("Owner",null));assertThat(panel.messageText()).contains("не записаны");
        verify(history,times(3)).details(1);verifyNoMoreInteractions(history);
    }

    static FieldHistory.Details saved(String entity,String payload){return new FieldHistory.Details(row(entity),payload);}
    static FieldHistory.Row row(String entity){return new FieldHistory.Row(1,Instant.parse("2026-12-04T08:30:00Z"),"UPDATE",entity,"17","admin",null,2,"S-17","Сохранённое имя",2,true);}
    private static List<HistoryDetailsPanel.Entry> rows(HistoryDetailsPanel panel){return panel.currentGrid().getDataProvider().fetch(new Query<>()).toList();}
    private static <T extends Component> List<T> find(Component parent,Class<T> type){var result=new ArrayList<T>();if(type.isInstance(parent))result.add(type.cast(parent));parent.getChildren().forEach(c->result.addAll(find(c,type)));return result;}
    private static HistoryLabels labels(){
        var factory=mock(EntityManagerFactory.class);var metamodel=mock(Metamodel.class);when(factory.getMetamodel()).thenReturn(metamodel);
        var types=Set.of(type(Owner.class),type(Early.class),type(Late.class));
        when(metamodel.getEntities()).thenReturn(types);return HistoryLabels.from(factory);
    }
    private static EntityType<?> type(Class<?> type){var entity=mock(EntityType.class);doReturn(type).when(entity).getJavaType();when(entity.getName()).thenReturn(type.getSimpleName());return entity;}
}
