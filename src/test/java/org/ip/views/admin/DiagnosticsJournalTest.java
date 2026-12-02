package org.ip.views.admin;

import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.Query;
import org.ipro.telemetry.api.OperationJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class DiagnosticsJournalTest {
    private final Clock clock=Clock.fixed(Instant.parse("2026-11-28T22:30:45Z"),ZoneOffset.UTC);
    @AfterEach void clear(){UI.setCurrent(null);}
    @Test void calendarPeriodsUseMoscowAndHaveFrozenUpperBoundary(){
        var today=DiagnosticsState.Period.capture(DiagnosticsState.Preset.TODAY,null,null,clock);
        assertThat(today.from()).isEqualTo(Instant.parse("2026-11-28T21:00:00Z"));
        assertThat(today.to()).isEqualTo(clock.instant());
        assertThat(DiagnosticsState.Period.capture(DiagnosticsState.Preset.DAYS7,null,null,clock).from())
                .isEqualTo(Instant.parse("2026-11-22T21:00:00Z"));
        var month=DiagnosticsState.Period.capture(DiagnosticsState.Preset.DAYS30,null,null,clock);
        assertThat(month.from()).isEqualTo(Instant.parse("2026-10-30T21:00:00Z"));
        assertThat(month.to()).isEqualTo(clock.instant());
        var custom=DiagnosticsState.Period.capture(DiagnosticsState.Preset.CUSTOM,LocalDate.of(2026,11,1),LocalDate.of(2026,11,2),clock);
        assertThat(custom.from()).isEqualTo(Instant.parse("2026-10-31T21:00:00Z"));
        assertThat(custom.to()).isEqualTo(Instant.parse("2026-11-02T21:00:00Z"));
        assertThatThrownBy(()->DiagnosticsState.Period.capture(DiagnosticsState.Preset.CUSTOM,LocalDate.of(2026,11,2),LocalDate.of(2026,11,1),clock))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void headerSearchDoesNotMovePeriodAndRefreshCapturesANewBoundary(){
        var state=new DiagnosticsState(clock);var periods=new ArrayList<DiagnosticsState.Period>();
        var later=Clock.offset(clock,Duration.ofMinutes(3));
        var header=new DiagnosticsHeader(state,periods::add,later);
        var initial=state.period();
        var exact=(TextField)ReflectionTestUtils.getField(header,"exact");exact.setValue(" target-id ");
        assertThat(state.exactId()).isEqualTo("target-id");assertThat(state.period()).isSameAs(initial);
        walk(header).filter(Button.class::isInstance).map(Button.class::cast).filter(b->"Обновить".equals(b.getText())).findFirst().orElseThrow().click();
        assertThat(state.period().to()).isEqualTo(later.instant());assertThat(periods).hasSize(2);
    }
    @Test @SuppressWarnings("unchecked") void invalidCustomDatesKeepLastValidPeriod(){
        var state=new DiagnosticsState(clock);var header=new DiagnosticsHeader(state,p->{},clock);
        var preset=(ComboBox<DiagnosticsState.Preset>)ReflectionTestUtils.getField(header,"preset");
        preset.setValue(DiagnosticsState.Preset.CUSTOM);
        var before=state.period();var from=(DatePicker)ReflectionTestUtils.getField(header,"from");
        from.setValue(LocalDate.of(2027,1,1));assertThat(state.period()).isSameAs(before);
    }
    @Test @SuppressWarnings("unchecked") void serverFetchAndCountSharePeriodAndFiltersWithExactOffset(){
        UI.setCurrent(new UI());var state=new DiagnosticsState(clock);state.exactId("target");
        var service=mock(OperationJournal.class);
        when(service.search(any(),any())).thenAnswer(call->Page.empty(call.getArgument(1)));
        var panel=new JournalPanel(service,state);panel.showTrace("trace");
        var fg=ReflectionTestUtils.getField(panel,"grid");
        var texts=(Map<String,TextField>)ReflectionTestUtils.getField(fg,"text");texts.get("user").setValue("alice");
        clearInvocations(service);
        var provider=panel.grid().getDataProvider();
        provider.fetch(new Query<>(150,100,List.of(),null,null)).toList();provider.size(new Query<>());
        var filters=org.mockito.ArgumentCaptor.forClass(OperationJournal.Filter.class);
        var pages=org.mockito.ArgumentCaptor.forClass(Pageable.class);verify(service,times(2)).search(filters.capture(),pages.capture());
        assertThat(filters.getAllValues().get(0)).isEqualTo(filters.getAllValues().get(1));
        assertThat(filters.getValue().to()).isEqualTo(clock.instant());assertThat(filters.getValue().user()).isEqualTo("alice");
        assertThat(filters.getValue().exactId()).isEqualTo("target");assertThat(filters.getValue().traceId()).isEqualTo("trace");
        assertThat(pages.getAllValues().getFirst().getOffset()).isEqualTo(150);
        assertThat(state.journal().filter().user()).isEqualTo("alice");
        assertThat(panel.grid().getThemeNames()).contains("compact");
        assertThat(panel.grid().getPageSize()).isEqualTo(50);
    }
    private static Stream<Component> walk(Component c){return Stream.concat(Stream.of(c),c.getChildren().flatMap(DiagnosticsJournalTest::walk));}

    @Test void clientRangeIsSplitIntoBoundedServerPagesWithoutLosingRows(){
        UI.setCurrent(new UI());var service=mock(OperationJournal.class);
        when(service.search(any(),any())).thenAnswer(call->{
            Pageable p=call.getArgument(1);
            var rows=java.util.stream.LongStream.range(p.getOffset()+1,p.getOffset()+p.getPageSize()+1)
                    .mapToObj(id->new OperationJournal.Row(new OperationJournal.Key(null,null,null,id),id,id,clock.instant(),"ACTION",
                            "alice","save:Document","Document",null,1.0,0,0.0,OperationJournal.Outcome.OK,false,1,null,null,null,null)).toList();
            return new org.springframework.data.domain.PageImpl<>(rows,p,1000);
        });
        var panel=new JournalPanel(service,new DiagnosticsState(clock));
        var rows=panel.grid().getDataProvider().fetch(new Query<>(150,300,List.of(),null,null)).toList();
        assertThat(rows).hasSize(300);assertThat(rows.getFirst().primaryEventId()).isEqualTo(151);
        assertThat(rows.getLast().primaryEventId()).isEqualTo(450);
        var pages=org.mockito.ArgumentCaptor.forClass(Pageable.class);verify(service,times(2)).search(any(),pages.capture());
        assertThat(pages.getAllValues()).extracting(Pageable::getPageSize).containsExactly(200,100);
        assertThat(pages.getAllValues()).extracting(Pageable::getOffset).containsExactly(150L,350L);
        assertThat(JournalPanel.outcomeName(OperationJournal.Outcome.WARNING)).isEqualTo("Предупреждение");
    }
}
