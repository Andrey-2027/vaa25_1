package org.ip.views.admin;

import java.time.*;
import org.ipro.telemetry.api.OperationJournal;
import org.ipro.telemetry.api.FieldHistory;
import org.springframework.data.domain.Sort;
import org.ipro.filtergrid.FilterSpecification;

/** View-local state; temporal boundaries are captured once, never during pagination. */
final class DiagnosticsState {
    enum Tab { JOURNAL, PRESENCE, ERRORS, TRACE, AGGREGATES, HISTORY }
    enum Preset { TODAY, DAYS7, DAYS30, CUSTOM }
    record Period(Preset preset, Instant from, Instant to, Instant refreshedAt) {
        static Period capture(Preset preset, LocalDate fromDate, LocalDate toDate, Clock clock) {
            Instant now=clock.instant(); LocalDate today=now.atZone(TelemetryUi.ZONE).toLocalDate();
            LocalDate start=switch(preset){case TODAY->today;case DAYS7->today.minusDays(6);case DAYS30->today.minusDays(29);case CUSTOM->fromDate;};
            if(start==null || (preset==Preset.CUSTOM && (toDate==null||toDate.isBefore(start))))
                throw new IllegalArgumentException("Укажите корректные даты периода");
            Instant end=preset==Preset.CUSTOM?toDate.plusDays(1).atStartOfDay(TelemetryUi.ZONE).toInstant():now;
            return new Period(preset,start.atStartOfDay(TelemetryUi.ZONE).toInstant(),end,now);
        }
    }
    record JournalPosition(OperationJournal.Filter filter, Sort sort, OperationJournal.Key selected,
                           int firstVisibleItem, Double splitterPosition) { }
    enum ListId { JOURNAL, TRACE, ERROR_GROUPS, ERROR_EVENTS, SEARCH }
    record Viewport(int firstVisibleItem, double top, double left) {
        static final Viewport START=new Viewport(0,0,0);
    }
    record TracePosition(Long selectedId, Sort sort, Instant from, Instant to, String exactId,
                         String quickSearch, FilterSpecification<?> filters, Viewport viewport, double splitterPosition) { }
    record ErrorKey(Integer version,String fingerprint,String operation) { }
    record HistoryRecord(String entity,String id) {
        HistoryRecord {java.util.Objects.requireNonNull(entity);java.util.Objects.requireNonNull(id);}
    }
    record HistoryPosition(FieldHistory.Filter filter,Sort sort,Long selectedId,
                           Viewport viewport,double divider,double verticalDivider,
                           HistoryDetailsPanel.State details,HistoryRecord record,
                           HistoryGridAdapter.Controls controls,FieldHistory.Details savedDetails,Period sharedPeriod) { }
    record ErrorPosition(ErrorKey selected, String user, String operation, Instant from, Instant to, Viewport viewport) { }
    private final java.util.Map<ListId,Viewport> viewports=new java.util.EnumMap<>(ListId.class);
    private TracePosition trace;
    private ErrorPosition errors;
    private String searchText="";
    private Period period;
    private Tab tab=Tab.JOURNAL;
    private String exactId="";
    private JournalPosition journal;
    DiagnosticsState(){this(Clock.systemUTC());}
    DiagnosticsState(Clock clock){period=Period.capture(Preset.DAYS7,null,null,clock);}
    Period period(){return period;} void period(Period value){period=value;}
    Tab tab(){return tab;} void tab(Tab value){tab=value;}
    String exactId(){return exactId;}
    void exactId(String value){
        exactId=value==null?"":value.strip();
        if(exactId.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) exactId=exactId.toLowerCase(java.util.Locale.ROOT);
    }
    JournalPosition journal(){return journal;} void journal(JournalPosition value){journal=value;}
    TracePosition trace(){return trace;} void trace(TracePosition value){trace=value;}
    ErrorPosition errors(){return errors;} void errors(ErrorPosition value){errors=value;}
    Viewport viewport(ListId id){return viewports.getOrDefault(id,Viewport.START);}
    void viewport(ListId id,Viewport value){viewports.put(id,value);}
    String searchText(){return searchText;} void searchText(String value){searchText=normalizeId(value);}
    static String normalizeId(String value){
        String result=value==null?"":value.strip();
        return result.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")?result.toLowerCase(java.util.Locale.ROOT):result;
    }
}
