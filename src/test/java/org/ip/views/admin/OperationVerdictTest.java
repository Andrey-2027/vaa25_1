package org.ip.views.admin;

import java.util.List;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.ipro.telemetry.api.AccessDenial;
import org.ipro.telemetry.api.ErrorDetails;
import org.ipro.telemetry.api.OperationDetailsReader;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.OperationTimeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

class OperationVerdictTest {
    private static final String KEY="v1:"+"a".repeat(64);
    static ObjectNode root() {
        return OperationQueriesViewTest.JSON.createObjectNode().put("schemaVersion",2).put("operationId","op")
                .put("instanceId","instance").put("runId","run").put("startedAt","2026-11-29T08:00:00Z").put("spanId","root").put("name","save:Nomenclature")
                .put("startMs",0).put("durationMs",100).put("selfMs",100).put("complete",true)
                .put("sqlCount",0).put("sqlTotalMs",0).put("sqlMaxMs",0)
                .put("ownSqlCount",0).put("ownSqlTotalMs",0).put("ownSqlMaxMs",0);
    }
    static ObjectNode statements(int count, String sql) {
        var root=root();root.put("sqlCount",count).put("ownSqlCount",count).put("sqlTotalMs",count)
                .put("ownSqlTotalMs",count).put("sqlMaxMs",1).put("ownSqlMaxMs",1);
        var list=root.putArray("sql");
        for(int n=0;n<count;n++)list.addObject().put("text",sql).put("ms",1).put("startMs",n*2)
                .put("endMs",n*2+1).put("executionId","sql-"+n).put("templateKey",KEY);
        return root;
    }
    static List<OperationVerdict.Finding> findings(String json,int threshold) {
        var data=OperationDetailsReader.read(json);
        return OperationVerdict.evaluate(data,OperationTimeline.from(data),OperationDetailsReader.readError(json),AccessDenial.read(json),null,threshold);
    }
    private static String rendered(ObjectNode root,int threshold){return OperationVerdict.render(findings(root.toString(),threshold));}
    @Test void onlyThresholdCrossingSelectHasAPossibleN1Hypothesis() {
        assertThat(rendered(statements(4,"select id from t"),5)).doesNotContain("Возможен N+1");
        String text=rendered(statements(5,"select id from t"),5);
        assertThat(text).contains("выполнений: 5", "Текущий порог сравнения: 5", "исторический порог не сохранён", "Возможен N+1", "стратегия не записаны");
        assertThat(text).doesNotContain("Точно N+1", "Нужен индекс", "База ни при чём");
        assertThat(rendered(statements(5,"select id from t"),9)).doesNotContain("Возможен N+1");
        assertThat(rendered(statements(5,"select id from t"),0)).contains("Порог сравнения не задан").doesNotContain("Возможен N+1");
    }
    @ParameterizedTest @ValueSource(strings={"update t set a=?", "with x as (select 1) select * from x", "/* select */ call proc()"})
    void unknownVerbOrDmlIsOnlyARepeatFact(String sql) {
        assertThat(rendered(statements(5,sql),5)).contains("выполнений: 5").doesNotContain("Возможен N+1");
    }
    @Test void identicalTextWithoutAnAuthoritativeTemplateKeyIsNotARepeatDiagnosis() {
        var raw=statements(6,"select id from t");raw.withArray("sql").forEach(s->((ObjectNode)s).remove("templateKey"));
        assertThat(rendered(raw,5)).doesNotContain("Возможен N+1", "Один сохранённый шаблон");
    }
    @Test void duplicateExecutionIdentityAndTruncationDoNotProduceN1() {
        var raw=statements(6,"select id from t");raw.withArray("sql").forEach(s->((ObjectNode)s).put("executionId","same"));
        assertThat(rendered(raw,5)).doesNotContain("Возможен N+1", "Один сохранённый шаблон");
        raw=statements(6,"select id from t");raw.withArray("sql").forEach(s->((ObjectNode)s).put("textTruncated",true));
        assertThat(rendered(raw,5)).doesNotContain("Возможен N+1");
    }
    @Test void l1AndTraceAreNotAddedTogetherAndFrequentMaximumIsNotASingleExecution() {
        var raw=statements(5,"select id from t");
        var summary=raw.putObject("sqlSummary").put("examplesEnabled",true).put("measuredExecutions",5)
                .put("executionsWithoutText",0).put("executionsWithoutTemplateBudget",0).put("trackedTemplates",1);
        summary.putArray("slowSql").addObject().put("ordinal",1).put("spanId","root").put("ms",1)
                .put("text","select id from t").put("templateKey",KEY);
        summary.putObject("repeatedSql").put("templateKey",KEY).put("count",5).put("totalMs",5).put("maxMs",1).put("exampleOrdinal",1);
        assertThat(rendered(raw,5)).contains("выполнений: 5", "Возможен N+1", "не полный список SQL").doesNotContain("выполнений: 10", "более половины");
        summary.withObject("/repeatedSql").put("maxMs",60).put("totalMs",65).remove("exampleOrdinal");
        assertThat(rendered(raw,5)).doesNotContain("Возможен N+1", "более половины");
    }
    @Test void aSingleMeasuredCallOverHalfIsDifferentFromSumOfRepeatedCalls() {
        var raw=statements(1,"select id from t");
        raw.put("sqlTotalMs",60).put("ownSqlTotalMs",60).put("sqlMaxMs",60).put("ownSqlMaxMs",60);
        ((ObjectNode)raw.at("/sql/0")).put("ms",60).put("endMs",60);
        assertThat(rendered(raw,5)).contains("60 мс из 100 мс", "более половины", "план выполнения").doesNotContain("Нужен индекс");
        ((ObjectNode)raw.at("/sql/0")).put("ms",50).put("endMs",50);
        raw.put("sqlTotalMs",50).put("ownSqlTotalMs",50).put("sqlMaxMs",50).put("ownSqlMaxMs",50);
        assertThat(rendered(raw,5)).doesNotContain("более половины");
    }
    @Test void serviceRemainderIsNotCpuOrKnownFormBuildingTime() {
        assertThat(rendered(root(),5)).contains("Вне вложенных сервисных вызовов: 100 мс", "собственный JDBC", "нельзя установить время CPU или построения формы");
        var invalid=root();invalid.put("startMs",-1);
        assertThat(rendered(invalid,5)).doesNotContain("Вне вложенных сервисных вызовов:");
    }
    @Test void oldUnknownAndPartialTreesOnlyOfferSupportedFacts() {
        for(String payload:List.of("", "{bad", "{\"name\":\"old\",\"durationMs\":100,\"sqlCount\":5}", "{\"schemaVersion\":99}"))
            assertThat(OperationVerdict.render(findings(payload,5))).contains("Полнота данных ограничена")
                    .doesNotContain("Возможен N+1", "более половины", "Вне вложенных сервисных вызовов:");
        var raw=root().put("complete",false).put("droppedFrames",4);
        assertThat(rendered(raw,5)).contains("Пропущено узлов: 4", "ограниченную по времени трассировку");
    }
    @Test void denialAndFailureFactsKeepTechnicalReferencesAndTruncation() {
        var data=OperationDetailsReader.read(root().toString());
        var denial=new AccessDenial("rls","RLS_DENIED","UPDATE","RLS:JOURNAL",null,"case","JOURNAL",27L,"Journal",null);
        var error=new ErrorDetails(List.of(new ErrorDetails.Cause("OuterException","message",List.of()),
                new ErrorDetails.Cause("java.sql.SQLException","hidden",List.of())),null,"23505","SQLSTATE",new ErrorDetails.Location("Svc","save"),true,false,true,false);
        String text=OperationVerdict.render(OperationVerdict.evaluate(data,OperationTimeline.from(data),error,denial,OperationJournal.Outcome.ERROR,5));
        assertThat(text).contains("RLS:JOURNAL", "Изменение (UPDATE)", "RLS_DENIED", "JOURNAL", "27", "OuterException → java.sql.SQLException", "SQLSTATE: 23505", "Svc.save", "полная причина по этой записи не устанавливается");
        assertThat(text).doesNotContain("Записанная корневая причина:");
    }
    @Test void aCompleteCoveredOperationHasFactsAndNoArtificialRecommendation() {
        var clean=root();clean.put("selfMs",20);
        var child=root().deepCopy();child.remove(List.of("schemaVersion","operationId","instanceId","runId"));
        child.put("spanId","child").put("parentSpanId","root").put("startMs",10).put("durationMs",80).put("selfMs",80);
        clean.putArray("children").add(child);
        assertThat(findings(clean.toString(),5)).singleElement().satisfies(f->{assertThat(f.hypothesis()).isNull();assertThat(f.check()).isNull();});
    }
}
