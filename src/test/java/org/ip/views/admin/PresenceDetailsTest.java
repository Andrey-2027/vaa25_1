package org.ip.views.admin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.details.Details;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.ipro.telemetry.api.RegistryReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PresenceDetailsTest {
    static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    final PresenceDetails.Actions actions = mock(PresenceDetails.Actions.class);
    @BeforeEach void setup() { UI.setCurrent(new UI()); }
    @AfterEach void cleanup() { UI.setCurrent(null); }
    @Test void v2DistinguishesUnknownAbsentAndLegacyEventsAndNeverReanchorsTime() {
        var view = view(); var owner = instance(NOW, 0, Set.of("WRITER_COUNTERS"));
        view.session(session("{\"schemaVersion\":2,\"observed\":{\"action\":true,\"browser\":false},\"running\":[]}", NOW.minusSeconds(90)), owner, NOW, true, true);
        assertThat(text(view)).contains("Событие было, время неизвестно", "Не наблюдалось", "Время входа неизвестно", "Устаревшие сведения", "1 мин").doesNotContain("Завершено успешно");
        view.session(session("{\"schemaVersion\":1,\"running\":[]}", null), owner, NOW, true, true);
        assertThat(text(view)).contains("Нет сведений о событии", "Давность неизвестна");
        assertThat(PresenceDetails.age(NOW.minusSeconds(600), NOW)).isEqualTo("10 мин назад");
        assertThat(PresenceDetails.age(NOW.plusSeconds(10), NOW)).isEqualTo("давность неизвестна");
        assertThat(PresenceDetails.event(NOW.minusSeconds(60), false, NOW)).contains("1 мин назад", "МСК");
    }
    @Test void operationsAreBoundedPublishedDurationsWithUnknownCoverageAndUnknownCompletionTime() {
        var view = view(); var owner = instance(NOW, 0, Set.of());
        view.session(session("""
                {"schemaVersion":2,"observed":{"action":true,"browser":true},"running":[
                {"operationId":"running","label":"report.generate","durationMs":123}],
                "lastCompleted":{"operationId":"done","label":"save","durationMs":42,"completedAt":null},"errorsLimited":true}
                """, NOW.minusSeconds(900)), owner, NOW, true, true);
        assertThat(text(view)).contains("123 мс", "42 мс", "время неизвестно", "возможен недосчёт", "Нет покрытия");
        verifyNoInteractions(actions);
        var button = walk(view).filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.getText().equals("Найти операцию в журнале")).findFirst().orElseThrow();
        button.click(); verify(actions).journal(any(UUID.class), eq(true), eq(false), eq("running"));
    }
    @Test void stoppedAndStaleAndUncoveredWriterAreDistinctAndFutureHeartbeatIsNotFresh() {
        var view = view(); view.instance(instance(NOW.minusSeconds(61), null, Set.of()), NOW, true, true);
        assertThat(text(view)).contains("Устаревшие сведения", "Нет покрытия", "Без отметки остановки");
        view.instance(instance(NOW.plusSeconds(1), 0, Set.of("WRITER_COUNTERS")), NOW, true, true);
        assertThat(text(view)).contains("позже снимка").doesNotContain("Свежие сведения");
        assertThat(view.freshness(NOW.minusSeconds(60), NOW)).contains("Свежие сведения");
        view.instance(new RegistryReader.Instance(UUID.randomUUID(),"stopped","DEV","pc",1,null,"build",1,Set.of(),
                NOW.minusSeconds(100),NOW.minusSeconds(80),"STOPPED",NOW.minusSeconds(80),0,0,0,null,1,null,null),NOW,true,true);
        assertThat(text(view)).contains("Штатно остановлена", "Остановка:");
    }
    @Test void malformedFutureAndMissingDetailsDoNotTurnIntoEmptySuccessfulOperationLists() {
        var view=view();
        for (String saved : List.of("bad", "{\"schemaVersion\":77,\"running\":[]}")) {
            view.session(session(saved,NOW),instance(NOW,0,Set.of()),NOW,false,false);
            assertThat(text(view)).doesNotContain("Выполняющихся операций нет");
            assertThat(walk(view).filter(Button.class::isInstance).map(Button.class::cast)).allMatch(button -> !button.isEnabled());
        }
    }
    @Test void sectionChoicesSurviveRefreshDifferentRowsClearAndSwitchingBetweenSessionAndJvm() {
        var view=view();var owner=instance(NOW,0,Set.of());
        view.session(session(null,NOW),owner,NOW,true,true);
        assertThat(sections(view)).allMatch(section -> "Технические сведения".equals(section.getSummaryText()) ? !section.isOpened() : section.isOpened());
        var stale=section(view,"За 15 минут · по этому сеансу");stale.setOpened(false);
        section(view,"Сеанс").setOpened(false);
        view.session(session(null,NOW.plusSeconds(1)),owner,NOW.plusSeconds(1),true,true);
        stale.setOpened(true); // A delayed event from a detached card must not replace the new choice.
        view.clear();view.session(session(null,NOW),owner,NOW,true,true);
        assertThat(section(view,"За 15 минут · по этому сеансу").isOpened()).isFalse();
        assertThat(section(view,"Сеанс").isOpened()).isFalse();assertThat(section(view,"Сейчас").isOpened()).isTrue();
        view.instance(owner,NOW,true,true);
        assertThat(section(view,"Технические сведения").isOpened()).isFalse();
        section(view,"Технические сведения").setOpened(true);section(view,"Запись журнала").setOpened(false);
        view.session(session(null,NOW),owner,NOW,true,true);
        assertThat(section(view,"Сеанс").isOpened()).isFalse();
        view.instance(instance(NOW,0,Set.of()),NOW,true,true);
        assertThat(section(view,"Технические сведения").isOpened()).isTrue();
        assertThat(section(view,"Запись журнала").isOpened()).isFalse();
        assertThat(sections(view)).extracting(Details::getSummaryText).containsExactly(
                "Экземпляр JVM","Запись журнала","Операции без действующего сеанса","Технические сведения");
        verifyNoInteractions(actions);
    }
    @Test void foldingOperationsKeepsTheirButtonsInsideTheSectionAndPreservesTheExactTarget() {
        var view=view();var owner=instance(NOW,1,Set.of());
        var value=session("{\"schemaVersion\":2,\"running\":[{\"operationId\":\"running\",\"label\":\"report.generate\",\"durationMs\":123}]}",NOW);
        view.session(value,owner,NOW,true,true);
        var running=section(view,"Выполняемые операции");running.setOpened(false);
        var button=walk(running).filter(Button.class::isInstance).map(Button.class::cast).filter(valueButton -> "Найти операцию в журнале".equals(valueButton.getText())).findFirst().orElseThrow();
        assertThat(walk(section(view,"Последняя завершённая операция")).filter(Button.class::isInstance)).isEmpty();
        verifyNoInteractions(actions);running.setOpened(true);button.click();
        verify(actions).journal(value.sessionKey(),true,false,"running");
    }
    private static List<Details> sections(PresenceDetails view){return view.getChildren().filter(Details.class::isInstance).map(Details.class::cast).toList();}
    private static Details section(PresenceDetails view,String title){return sections(view).stream().filter(s->title.equals(s.getSummaryText())).findFirst().orElseThrow();}
    private PresenceDetails view(){return new PresenceDetails(Duration.ofSeconds(60),Duration.ofMinutes(5),actions);}
    @Test void delayedClosingExplainsWaitingWithoutClaimingPhysicalCompletion() {
        var view = view(); var owner = instance(NOW, 0, Set.of());
        var value = new RegistryReader.Session(UUID.randomUUID(), owner.runId(), "alice", NOW, null, null, null, 0,
                "{\"schemaVersion\":2,\"running\":[],\"closure\":{\"state\":\"WAITING_LOCK\",\"waitMillis\":660000,\"delayed\":true}}",
                null, null, "CLOSING", NOW, "REVOKED", 1, NOW);
        view.session(value, owner, NOW, true, true);
        assertThat(text(view)).contains("Завершение задерживается", "Занята блокировка сеанса Vaadin", "660 с");
    }
    static RegistryReader.Instance instance(Instant heartbeat,Integer running,Set<String> capabilities){
        return new RegistryReader.Instance(UUID.randomUUID(),"desktop","DEV","pc",12,8080,"build",1,capabilities,
                NOW.minusSeconds(1000),heartbeat,"UP",null,0,0,0,null,1,running,null);
    }
    static RegistryReader.Session session(String json,Instant published){
        return new RegistryReader.Session(UUID.randomUUID(),UUID.randomUUID(),"alice",null,null,null,"Orders",3,json,
                null,null,"ACTIVE",NOW,null,1,published);
    }
    static String text(Component view){return String.join("\n",walk(view).filter(Span.class::isInstance).map(Span.class::cast).map(Span::getText).toList());}
    static Stream<Component> walk(Component view){return Stream.concat(Stream.of(view),view.getChildren().flatMap(PresenceDetailsTest::walk));}
}
