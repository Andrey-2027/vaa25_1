package org.ip.views.admin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout.Orientation;
import com.vaadin.flow.component.textfield.TextArea;
import org.ipro.telemetry.api.OperationDetails;
import org.ipro.telemetry.api.OperationTimeline;

/** Bounded presentation of one already-read operation; all measurements come from the platform model. */
final class OperationQueriesView extends VerticalLayout {
    enum Kind { TRACE, EXAMPLE, TEMPLATE }
    record QueryRow(int id, Kind kind, OperationDetails.Node owner, OperationDetails.Statement statement,
                    OperationDetails.SqlExample example, OperationDetails.RepeatedSql repeated,
                    boolean positioned, String role, boolean ambiguous) {
        String original() { return statement != null ? statement.text() : example == null ? null : example.text(); }
        Double duration() { return statement != null ? statement.durationMs() : example == null ? null : example.durationMs(); }
        boolean truncated() { return statement != null ? statement.textTruncated() : example != null && example.textTruncated(); }
        String ownerLabel() { return owner == null ? "Узел не определён" : DiagnosticsNames.operation(owner.name()); }
        String sourceLabel() { return switch(kind) { case TRACE -> "Сохранённое исполнение"; case EXAMPLE -> "L1 · пример"; case TEMPLATE -> "L1 · шаблон без примера"; }; }
        @Override public int hashCode() { return id; }
        @Override public boolean equals(Object other) { return other instanceof QueryRow row && row.id == id; }
    }
    private final Grid<QueryRow> grid = new Grid<>();
    private final TextArea sql = new TextArea("SQL выбранного запроса");
    private final TextArea metrics = new TextArea("Сохранённые показатели");
    private final Span notice = new Span();
    private final Checkbox formatted = new Checkbox("Форматировать SQL", true);
    private final Button copy = new Button("Копировать исходный SQL");
    private final Button owner = new Button("К выполняющему узлу");
    private final List<QueryRow> rows;
    private final Consumer<OperationDetails.Node> reveal;

    OperationQueriesView(OperationDetails data, OperationTimeline timeline, Consumer<OperationDetails.Node> reveal) {
        this.reveal = reveal;
        rows = rows(data, timeline);
        setSizeFull(); setPadding(false); setSpacing(false);
        getStyle().set("min-height", "0").set("min-width", "0").set("overflow", "hidden");
        var coverage = new Span(coverage(data,timeline,rows));
        coverage.getStyle().set("flex-shrink", "0").set("max-height", "6em").set("overflow", "auto");
        coverage.addClassName("tl-payload-legend");coverage.getElement().setAttribute("role", "status");add(coverage);
        grid.addColumn(QueryRow::sourceLabel).setHeader("Источник").setWidth("150px").setFlexGrow(0);
        grid.addColumn(QueryRow::ownerLabel).setHeader("Выполняющий узел").setFlexGrow(1);
        grid.addColumn(r -> caption(r.original())).setHeader("SQL").setFlexGrow(2);
        grid.addColumn(r -> PayloadTreeView.number(r.duration())).setHeader("JDBC, мс").setWidth("100px").setFlexGrow(0);
        grid.addColumn(r -> r.positioned() ? PayloadTreeView.number(r.statement().startMs()) : "—")
                .setHeader("Начало, мс").setWidth("110px").setFlexGrow(0);
        grid.setSizeFull();grid.addThemeVariants(GridVariant.LUMO_COMPACT);grid.setItems(rows);
        grid.asSingleSelect().addValueChangeListener(e -> show(e.getValue()));
        sql.setReadOnly(true);sql.setSizeFull();sql.getStyle().set("min-height", "0").set("font-family", "var(--lumo-font-family-monospace, monospace)");
        metrics.setReadOnly(true);metrics.setSizeFull();metrics.getStyle().set("min-height", "0");
        formatted.addValueChangeListener(e -> renderSql());
        copy.addClickListener(e -> grid.asSingleSelect().getOptionalValue().ifPresent(row -> TelemetryUi.copyText(row.original())));
        owner.addClickListener(e -> grid.asSingleSelect().getOptionalValue().filter(r -> r.owner()!=null)
                .ifPresent(row -> reveal.accept(row.owner())));
        owner.addThemeVariants(ButtonVariant.LUMO_SMALL);copy.addThemeVariants(ButtonVariant.LUMO_SMALL);
        var tools = new HorizontalLayout(owner,copy,formatted);tools.setWrap(true);tools.setSpacing(false);
        tools.setAlignItems(Alignment.CENTER);tools.getStyle().set("gap", "6px").set("flex-shrink", "0");
        notice.getElement().setAttribute("role", "status");notice.getStyle().set("flex-shrink", "0").set("max-height", "5em").set("overflow", "auto");
        var texts = new SplitLayout(metrics,sql);texts.setOrientation(Orientation.VERTICAL);
        texts.setSizeFull();texts.setSplitterPosition(35);texts.getStyle().set("min-height", "0").set("min-width", "0");
        var inspector = new VerticalLayout(tools,notice,texts);inspector.setPadding(false);inspector.setSpacing(false);inspector.setSizeFull();
        inspector.getStyle().set("min-width", "0").set("min-height", "0").set("overflow", "hidden");inspector.setFlexGrow(1,texts);
        var split = new SplitLayout(grid,inspector);split.setSizeFull();split.setSplitterPosition(52);
        split.getStyle().set("min-height", "0").set("min-width", "0");add(split);setFlexGrow(1,split);
        show(null);
    }

    private void show(QueryRow row) {
        boolean hasText = row != null && row.original()!=null && !row.original().isBlank();
        owner.setEnabled(row!=null && row.owner()!=null && !row.ambiguous());
        copy.setEnabled(hasText);formatted.setEnabled(hasText);
        metrics.setValue(row == null ? "Выберите сохранённый запрос." : describe(row));
        renderSql();
    }
    private void renderSql() {
        var row=grid.asSingleSelect().getValue();
        if(row==null){sql.clear();notice.setText("");return;}
        var warnings=new ArrayList<String>();
        if(row.truncated())warnings.add("Текст SQL сокращён при записи.");
        if(row.ambiguous())warnings.add("Номер примера неоднозначен. Строки оставлены раздельными; переход к узлу отключён.");
        if(row.original()==null||row.original().isBlank()){
            warnings.add("Текст SQL не сохранён. Доступны только записанные показатели.");sql.clear();
        } else {
            var result=formatted.getValue()?QueryTextFormatter.format(row.original()):new QueryTextFormatter.Result(row.original(),false,null);
            sql.setValue(result.text());if(result.limitation()!=null)warnings.add(result.limitation());
        }
        notice.setText(String.join(" ",warnings));
    }
    private static String describe(QueryRow r) {
        var text=new StringBuilder(r.sourceLabel()).append("\n").append(r.role())
                .append("\nЗаписанный владелец: ").append(r.ownerLabel())
                .append("\nДлительность исполнения JDBC: ").append(value(r.duration())).append(" мс");
        if(r.statement()!=null){
            var s=r.statement();text.append("\nИсполнение: ").append(s.executionId()==null?"Идентификатор не сохранён":s.executionId());
            text.append("\nСохранённые границы: ").append(value(s.startMs())).append(" … ").append(value(s.endMs())).append(" мс")
                    .append(r.positioned()?"\nПоложение подтверждено общей моделью водопада.":"\nПоложение на шкале не подтверждено; время начала не восстанавливается.");
            if(s.batch())text.append("\nBatch: один JDBC-вызов; количество строк не измерено.");
            s.limitations().stream().map(DiagnosticsNames::limitation).distinct().forEach(l->text.append('\n').append(l));
        }else if(r.example()!=null){
            text.append("\nНомер сохранённого примера: ").append(r.example().ordinal())
                    .append("\nНачало и окончание L1-примера не записаны.");
            if(r.example().batch())text.append("\nBatch: один JDBC-вызов.");
        }
        if(r.repeated()!=null){var group=r.repeated();
            text.append("\n\nЧастый шаблон — статистика учтённых выполнений:")
                    .append("\nКоличество: ").append(group.count()).append("\nСумма JDBC: ").append(group.totalMs())
                    .append(" мс\nМаксимум JDBC: ").append(group.maxMs()).append(" мс")
                    .append(group.multipleSpans()?"\nШаблон выполнялся у разных узлов; владелец примера не является владельцем всей группы.":"");
        }
        return text.toString();
    }
    private static String value(Double number){return number==null?"Не сохранено":number.toString();}
    private static String caption(String original){
        if(original==null||original.isBlank())return "Текст не сохранён";
        String oneLine=original.replaceAll("\\s+"," ");return oneLine.length()>100?oneLine.substring(0,100)+"…":oneLine;
    }
    private static String coverage(OperationDetails data,OperationTimeline timeline,List<QueryRow> rows){
        long trace=rows.stream().filter(r->r.kind()==Kind.TRACE).count();
        long examples=rows.stream().filter(r->r.kind()==Kind.EXAMPLE).count();
        var c=timeline.coverage();
        var text=new StringBuilder("Измерено JDBC: ").append(c.measured()==null?"Неизвестно":c.measured())
                .append(" · Сохранённых исполнений: ").append(trace)
                .append(" · Подтверждено на шкале: ").append(c.positioned())
                .append(" · Пропущено подробностей: ").append(c.missingDetails()==null?"Неизвестно":c.missingDetails());
        if(data.sqlSummary()!=null){var s=data.sqlSummary();
            text.append("\nL1 — ограниченные примеры, не полный список: ").append(examples)
                    .append(" · Измерено по L1: ").append(s.measuredExecutions())
                    .append(" · Без текста: ").append(s.executionsWithoutText())
                    .append(" · Без учёта шаблона: ").append(s.executionsWithoutTemplateBudget());
            if(!s.examplesEnabled())text.append(" · Сохранение L1-примеров отключено.");
            if(s.examplesOmitted())text.append(" · Часть примеров отброшена по бюджету payload.");
            text.append(" Примеры не складываются с TRACE-исполнениями.");
        }
        if(rows.isEmpty())text.append("\nСохранённых запросов нет. Имеющиеся счётчики не означают наличие текстов SQL.");
        if(c.partial()||!data.complete())text.append("\nДанные частичные; показатели операции и сохранённые подробности различаются.");
        return text.toString();
    }

    static List<QueryRow> rows(OperationDetails data,OperationTimeline timeline) {
        var rows=new ArrayList<QueryRow>();var nodes=new HashMap<String,List<OperationDetails.Node>>();
        collect(data.root(),timeline.root(),rows,nodes);
        var summary=data.sqlSummary();
        if(summary!=null){
            var examples=new ArrayList<OperationDetails.SqlExample>(summary.slowSql());
            var repeated=summary.repeatedSql();
            if(repeated!=null&&repeated.example()!=null&&!examples.contains(repeated.example()))examples.add(repeated.example());
            var ordinalCounts=new HashMap<Integer,Integer>();examples.forEach(e->ordinalCounts.merge(e.ordinal(),1,Integer::sum));
            for(var e:examples){
                boolean frequent=repeated!=null&&e.equals(repeated.example());
                boolean ambiguous=ordinalCounts.get(e.ordinal())>1;
                var owners=nodes.getOrDefault(e.spanId(),List.of());
                var owner=!ambiguous&&owners.size()==1?owners.getFirst():null;
                String role=(summary.slowSql().contains(e)?"Пример по длительности":"")
                        +(frequent?(summary.slowSql().contains(e)?" и частоте":"Пример частого шаблона"):"");
                rows.add(new QueryRow(rows.size()+1,Kind.EXAMPLE,owner,null,e,frequent?repeated:null,false,role,ambiguous));
            }
            if(repeated!=null&&repeated.example()==null)rows.add(new QueryRow(rows.size()+1,Kind.TEMPLATE,null,null,null,repeated,false,
                    "Текст примера частого шаблона не сохранён.",false));
        }
        return List.copyOf(rows);
    }
    private static void collect(OperationDetails.Node node,OperationTimeline.Breakdown breakdown,List<QueryRow> rows,
                                Map<String,List<OperationDetails.Node>> nodes) {
        if(node.spanId()!=null)nodes.computeIfAbsent(node.spanId(),key->new ArrayList<>()).add(node);
        Set<String> positioned=new HashSet<>();breakdown.positionedSql().forEach(s->positioned.add(s.executionId()));
        var saved=new ArrayList<OperationDetails.Statement>();
        breakdown.sql().groups().forEach(g->saved.addAll(g.executions()));saved.addAll(breakdown.sql().ungroupedExecutions());
        for(var s:saved)rows.add(new QueryRow(rows.size()+1,Kind.TRACE,node,s,null,null,positioned.contains(s.executionId()),"Сохранённое исполнение",false));
        for(int i=0;i<node.children().size();i++)collect(node.children().get(i),breakdown.children().get(i),rows,nodes);
    }
    Grid<QueryRow> grid(){return grid;}
    List<QueryRow> rows(){return rows;}
}
