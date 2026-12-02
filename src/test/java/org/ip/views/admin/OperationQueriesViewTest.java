package org.ip.views.admin;

import java.util.List;
import java.util.stream.Stream;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.textfield.TextArea;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationTimeline;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class OperationQueriesViewTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static ObjectNode detailed() throws Exception {
        var root=(ObjectNode)JSON.readTree(DiagnosticsPreviewTest.savedTree(false));
        ((ObjectNode)root.at("/children/0/children/0/sql/0")).put("startMs",25).put("endMs",30).put("executionId","sql-1");
        return root;
    }
    static ObjectNode l1() throws Exception {
        var root=detailed();((ObjectNode)root.at("/children/0/children/0")).remove("sql");
        var s=root.putObject("sqlSummary").put("examplesEnabled",true).put("measuredExecutions",4)
                .put("executionsWithoutText",1).put("executionsWithoutTemplateBudget",1).put("trackedTemplates",1);
        String key="v1:"+"a".repeat(64);
        s.putArray("slowSql").addObject().put("ordinal",2).put("spanId","b").put("ms",0.125)
                .put("text","select item, 'where  x' as original from example where id = ?")
                .put("textTruncated",true).put("templateKey",key);
        s.withArray("slowSql").addObject().put("ordinal",3).put("spanId","root").put("ms",0.05).put("batch",true);
        s.putObject("repeatedSql").put("templateKey",key).put("count",2).put("totalMs",0.25)
                .put("maxMs",0.125).put("multipleSpans",true).put("exampleOrdinal",2);
        return root;
    }
    @Test void detailedRowsReuseTheValidatedMeasurementsAndExactOwner() throws Exception {
        var data=org.ipro.telemetry.api.OperationDetailsReader.read(detailed().toString());
        var rows=OperationQueriesView.rows(data,OperationTimeline.from(data));
        assertThat(rows).hasSize(1);var r=rows.getFirst();
        assertThat(r.owner()).isSameAs(data.root().children().getFirst().children().getFirst());
        assertThat(r.positioned()).isTrue();assertThat(r.duration()).isEqualTo(5.0);
        assertThat(r.original()).isEqualTo("select id, name from nomenclature where id = ?");
        var raw=detailed();((ObjectNode)raw.at("/children/0/children/0/sql/0")).put("endMs",200);
        var invalid=org.ipro.telemetry.api.OperationDetailsReader.read(raw.toString());
        assertThat(OperationQueriesView.rows(invalid,OperationTimeline.from(invalid))).singleElement()
                .satisfies(row-> {assertThat(row.positioned()).isFalse();assertThat(row.duration()).isEqualTo(5.0);});
    }
    @Test void l1MergesTheSameSlowAndFrequentSampleButNeverInventsAnInterval() throws Exception {
        var data=org.ipro.telemetry.api.OperationDetailsReader.read(l1().toString());var rows=OperationQueriesView.rows(data,OperationTimeline.from(data));
        assertThat(rows).hasSize(2);var r=rows.getFirst();
        assertThat(r.role()).contains("длительности", "частоте");assertThat(r.repeated().count()).isEqualTo(2);
        assertThat(r.owner()).isSameAs(data.root().children().getFirst().children().getFirst());
        assertThat(r.positioned()).isFalse();assertThat(r.statement()).isNull();assertThat(r.truncated()).isTrue();
        assertThat(rows.getLast().original()).isNull();
    }
    @Test void querySelectionTogglesPresentationAndRevealsOnlyTheSavedOwner() throws Exception {
        var data=org.ipro.telemetry.api.OperationDetailsReader.read(l1().toString());var owners=new java.util.ArrayList<OperationDetails.Node>();
        var view=new OperationQueriesView(data,OperationTimeline.from(data),owners::add);
        var row=view.rows().getFirst();view.grid().select(row);
        assertThat(area(view,"SQL выбранного запроса").getValue()).contains("\nfrom", "'where  x'");
        checkbox(view).setValue(false);assertThat(area(view,"SQL выбранного запроса").getValue()).isEqualTo(row.original());
        checkbox(view).setValue(true);assertThat(row.original()).doesNotContain("\n");
        button(view,"К выполняющему узлу").click();assertThat(owners).containsExactly(row.owner());
        assertThat(area(view,"Сохранённые показатели").getValue()).contains("Начало и окончание L1-примера не записаны", "разных узлов", "Количество: 2");
        assertThat(spans(view)).anyMatch(s->s.contains("сокращён при записи"));
        view.grid().select(view.rows().getLast());
        assertThat(button(view,"Копировать исходный SQL").isEnabled()).isFalse();
        assertThat(checkbox(view).isEnabled()).isFalse();assertThat(area(view,"SQL выбранного запроса").getValue()).isEmpty();
    }
    @Test void omittedExamplesRetainTemplateStatisticsAndExplicitCoverage() throws Exception {
        var raw=l1();var s=(ObjectNode)raw.path("sqlSummary");s.putArray("slowSql");s.put("examplesOmitted",true);
        ((ObjectNode)s.path("repeatedSql")).remove("exampleOrdinal");
        var data=org.ipro.telemetry.api.OperationDetailsReader.read(raw.toString());var view=new OperationQueriesView(data,OperationTimeline.from(data),n->{});
        assertThat(view.rows()).singleElement().satisfies(r->{assertThat(r.kind()).isEqualTo(OperationQueriesView.Kind.TEMPLATE);assertThat(r.owner()).isNull();});
        view.grid().select(view.rows().getFirst());assertThat(button(view,"К выполняющему узлу").isEnabled()).isFalse();
        assertThat(area(view,"Сохранённые показатели").getValue()).contains("Количество: 2", "0.25");
        assertThat(spans(view)).anyMatch(t->t.contains("отброшена по бюджету")&&t.contains("Без текста: 1"));
    }
    @Test void absentOldAndInvalidPayloadsDoNotInventQueries() {
        for(String json:List.of("", "{bad", "{\"name\":\"old\",\"sqlCount\":4}")) {
            var data=org.ipro.telemetry.api.OperationDetailsReader.read(json);var view=new OperationQueriesView(data,OperationTimeline.from(data),n->{});
            assertThat(view.rows()).isEmpty();assertThat(button(view,"К выполняющему узлу").isEnabled()).isFalse();
            assertThat(spans(view)).anyMatch(s->s.contains("Сохранённых запросов нет"));
        }
    }
    private static Stream<Component> walk(Component c){return Stream.concat(Stream.of(c),c.getChildren().flatMap(OperationQueriesViewTest::walk));}
    private static Button button(Component c,String label){return walk(c).filter(Button.class::isInstance).map(Button.class::cast).filter(b->b.getText().equals(label)).findFirst().orElseThrow();}
    private static Checkbox checkbox(Component c){return walk(c).filter(Checkbox.class::isInstance).map(Checkbox.class::cast).findFirst().orElseThrow();}
    private static TextArea area(Component c,String label){return walk(c).filter(TextArea.class::isInstance).map(TextArea.class::cast).filter(t->t.getLabel().equals(label)).findFirst().orElseThrow();}
    private static List<String> spans(Component c){return walk(c).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).toList();}
}
