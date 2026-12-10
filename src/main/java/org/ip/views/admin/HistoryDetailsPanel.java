package org.ip.views.admin;

import java.util.*;
import java.util.function.Consumer;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridSortOrder;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.data.provider.Query;
import com.vaadin.flow.data.provider.SortDirection;
import org.ipro.filtergrid.TextFilter;
import org.ipro.filtergrid.inmemory.InMemoryFilterGrid;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistoryDetails;
import org.ipro.telemetry.api.FieldHistoryDetailsReader;

/** Saved-data inspector. Only the host loads an event; filters and value dialogs do no I/O. */
final class HistoryDetailsPanel extends VerticalLayout {
    private static final String FIELDS="fields";
    private final HistoryLabels labels;
    private final Span caption=new Span(),metadata=new Span(),notice=new Span(),message=new Span();
    private final com.vaadin.flow.component.shared.Tooltip captionHint=com.vaadin.flow.component.shared.Tooltip.forComponent(caption);
    private final com.vaadin.flow.component.shared.Tooltip metadataHint=com.vaadin.flow.component.shared.Tooltip.forComponent(metadata);
    private final com.vaadin.flow.component.shared.Tooltip noticeHint=com.vaadin.flow.component.shared.Tooltip.forComponent(notice);
    private final Button expand=new Button("Развернуть"),retry=new Button("Повторить");
    private final Tabs tabs=new Tabs();
    private final VerticalLayout body=area();
    private final HorizontalLayout navigation=new HorizontalLayout();
    private final Map<Tab,String> tabKeys=new LinkedHashMap<>();
    private final Map<String,SectionView> sections=new LinkedHashMap<>();
    private final Map<String,Page> pages=new LinkedHashMap<>();
    // View-local state is bounded even when browsing events with many retired section types.
    private final Map<String,PageState> remembered=new LinkedHashMap<>(16,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,PageState> e){return size()>201;}
    };
    private String selectedKey,entity;
    private FieldHistoryDetails snapshot;
    private Runnable onRetry=()->{};
    private Consumer<Boolean> onExpand=v->{};
    private boolean expanded,rebuilding;

    HistoryDetailsPanel(HistoryLabels labels){
        this.labels=labels;setSizeFull();setPadding(false);setSpacing(false);addClassName("tl-history-details");
        caption.addClassName("tl-history-caption");metadata.addClassName("tl-history-meta");
        notice.addClassNames("tl-history-notice","tl-history-meta");notice.setVisible(false);notice.getElement().setAttribute("role","status");notice.getElement().setAttribute("tabindex","0");
        message.getElement().setAttribute("role","status");
        expand.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
        expand.addClickListener(e->setExpanded(!expanded));expand.setEnabled(false);
        retry.addClickListener(e->onRetry.run());retry.setVisible(false);
        var heading=new HorizontalLayout(caption,navigation,expand);heading.setWidthFull();heading.setAlignItems(Alignment.CENTER);heading.setWrap(true);
        heading.setFlexGrow(1,caption);heading.addClassName("tl-history-heading");
        tabs.setWidthFull();tabs.addClassName("tl-history-tabs");tabs.setVisible(false);
        tabs.addSelectedChangeListener(e->{if(!rebuilding && e.getSelectedTab()!=null)select(tabKeys.get(e.getSelectedTab()));});
        navigation.setWrap(true);navigation.addClassName("tl-history-navigation");
        var info=new HorizontalLayout(metadata,notice);info.setWidthFull();info.setWrap(true);info.setSpacing(false);info.addClassName("tl-history-info");
        add(heading,info,tabs,message,retry,body);setFlexGrow(1,body);empty();
    }
    void navigation(Component... actions){navigation.add(actions);}
    void onExpand(Consumer<Boolean> action){onExpand=action;}
    void onRetry(Runnable action){onRetry=action;}
    void setExpanded(boolean value){expanded=value;expand.setText(value?"Вернуть список":"Развернуть");expand.getElement().setAttribute("aria-expanded",String.valueOf(value));onExpand.accept(value);}
    boolean expanded(){return expanded;}
    void empty(){reset();caption.setText("Подробности события");metadata.setText("");message.setText("Выберите событие в списке.");}
    void loading(FieldHistory.Row row){reset();header(row);message.setText("Загрузка подробностей…");}
    void unavailable(FieldHistory.Row row,boolean failed,boolean denied){
        reset();header(row);message.setText(denied?"Недостаточно прав для просмотра подробностей.":failed?"Не удалось загрузить событие.":"Событие больше недоступно. Обновите список.");
        retry.setVisible(failed&&!denied);
    }
    void show(FieldHistory.Details saved){
        reset();header(saved.row());entity=saved.row().entity();snapshot=FieldHistoryDetailsReader.read(saved);
        if(snapshot.state()!=FieldHistory.SummaryState.READABLE){
            message.setText(switch(snapshot.state()){
                case ABSENT->"Подробности не записаны.";case UNSUPPORTED_VERSION->"Версия подробностей не поддерживается.";
                default->"Сохранённые подробности не читаются.";});return;
        }
        expand.setEnabled(true);tabs.setVisible(true);message.setText("");
        var warnings=new ArrayList<String>();
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.SECTIONS_OMITTED))warnings.add("Часть разделов не сохранена"+suffix(snapshot.capture()==null?null:snapshot.capture().omittedSections()));
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.FIELDS_OMITTED))warnings.add("Часть полей не сохранена"+suffix(snapshot.capture()==null?null:snapshot.capture().omittedFields()));
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.PAYLOAD_TRUNCATED))warnings.add("Снимок сокращён при записи");
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.VALUES_TRUNCATED))warnings.add("Некоторые значения или подписи сокращены при записи");
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.RECORD_LABEL_TRUNCATED))warnings.add("Подпись события сокращена при записи");
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.CAPTURE_UNKNOWN))warnings.add("Полнота старого снимка неизвестна");
        if(!snapshot.readNotices().isEmpty())warnings.add(snapshot.readNotices().contains(FieldHistoryDetails.ReadNotice.READ_LIMIT)
            ?"Достигнут предел безопасного чтения; показана часть сохранённых подробностей":"В снимке есть неизвестные виды значений или действий");
        if(snapshot.notices().contains(FieldHistory.SummaryNotice.ROWS_OMITTED))warnings.add("Есть несохранённые строки; сведения по разделам ниже");
        notice.setText("⚠ Полнота");notice.setTitle(String.join(" · ",warnings));noticeHint.setText(String.join(" · ",warnings));notice.getElement().setAttribute("aria-label",String.join(" · ",warnings));notice.setVisible(!warnings.isEmpty());
        var ordered=new ArrayList<>(snapshot.sections());ordered.sort(Comparator
            .comparing((FieldHistoryDetails.Section s)->!labels.knownSection(entity,s.path()))
            .thenComparingInt(s->labels.sectionOrder(entity,s.path())).thenComparing(FieldHistoryDetails.Section::path).thenComparing(FieldHistoryDetails.Section::key));
        var occurrences=new HashMap<String,Integer>();
        rebuilding=true;
        try{
            addTab(FIELDS,"Реквизиты "+snapshot.fields().size(),"Сохранённые изменения полей записи");
            for(var section:ordered){
                int occurrence=occurrences.merge(section.path(),1,Integer::sum);
                String key="section:"+section.path()+"#"+occurrence;
                sections.put(key,new SectionView(section,labels.section(entity,section.path())));
                addTab(key,labels.section(entity,section.path())+" "+number(section.rows().total()),
                    labels.section(entity,section.path())+" · изменённых строк: "+number(section.rows().total())+" · ключ: "+section.path());
            }
            if(!tabKeys.containsValue(selectedKey)||FIELDS.equals(selectedKey)&&snapshot.fields().isEmpty()&&!sections.isEmpty())
                selectedKey=!snapshot.fields().isEmpty()||sections.isEmpty()?FIELDS:sections.keySet().iterator().next();
            tabs.setSelectedTab(tabKeys.entrySet().stream().filter(e->e.getValue().equals(selectedKey)).findFirst().orElseThrow().getKey());
        }finally{rebuilding=false;}
        select(selectedKey);
    }
    private void reset(){
        pages.forEach((key,page)->remembered.put(entity+"/"+key,page.capture()));pages.clear();sections.clear();tabKeys.clear();
        rebuilding=true;try{tabs.removeAll();}finally{rebuilding=false;}
        body.removeAll();tabs.setVisible(false);retry.setVisible(false);notice.setVisible(false);expand.setEnabled(expanded);snapshot=null;
    }
    private void header(FieldHistory.Row row){
        caption.setText(row.historicalNameAvailable()||row.historicalCodeAvailable()?HistoryPanel.recordLabel(row):labels.entity(row.entity())+" #"+row.entityId());
        caption.setTitle(HistoryPanel.recordLabel(row));caption.getElement().setAttribute("tabindex","0");
        captionHint.setText(HistoryPanel.recordLabel(row));
        var time=java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(TelemetryUi.ZONE).format(row.changedAt());
        metadata.setText(time+" · "+HistoryPanel.actionName(row.changeType())+" · "+(row.userId()==null?"пользователь не записан":row.userId()));
        metadata.setTitle(labels.entity(row.entity())+" · #"+row.entityId()+" · "+TelemetryUi.formatTime(row.changedAt())+" · событие #"+row.id());
        metadata.getElement().setAttribute("tabindex","0");
        metadataHint.setText(metadata.getElement().getAttribute("title"));
    }
    private void addTab(String key,String text,String title){
        var label=new Span(text);label.addClassName("tl-history-tab-label");label.setTitle(title);
        var tab=new Tab(label);tab.getElement().setAttribute("title",title);tab.getElement().setAttribute("data-section",key);
        tabKeys.put(tab,key);tabs.add(tab);
    }
    void select(String key){
        if(snapshot==null||!tabKeys.containsValue(key))return;
        selectedKey=key;body.removeAll();
        var page=pages.computeIfAbsent(key,k->new Page(k,remembered.getOrDefault(entity+"/"+k,PageState.empty())));body.add(page);body.setFlexGrow(1,page);
        rebuilding=true;try{tabs.setSelectedTab(tabKeys.entrySet().stream().filter(e->e.getValue().equals(key)).findFirst().orElseThrow().getKey());}finally{rebuilding=false;}
    }
    private List<Entry> entries(String key){
        var result=new ArrayList<Entry>();
        if(key.equals(FIELDS)){
            for(var field:snapshot.fields())result.add(entry(field,null));
        }else for(var row:sections.get(key).section().changes()){
            if(row.changes().isEmpty())result.add(new Entry(row.key(),row.key(),clean(row.id()),clean(row.lineNumber()),rowLabel(row),"Поля строки не записаны",sections.get(key).section().path(),"Не записано","Не записано",false,row.action(),null,null));
            else for(var field:row.changes())result.add(entry(field,row));
        }
        return result;
    }
    private Entry entry(FieldHistoryDetails.Field field,FieldHistoryDetails.Row row){
        return new Entry(field.key(),row==null?null:row.key(),row==null?"":clean(row.id()),row==null?"":clean(row.lineNumber()),row==null?"":rowLabel(row),
            labels.detailField(entity,field.path()),field.path(),display(field.before()),display(field.after()),labels.serviceField(entity,field.path()),
            row==null?null:row.action(),field.before(),field.after());
    }
    private static String rowLabel(FieldHistoryDetails.Row row){
        String text=row.name()!=null&&!row.name().isBlank()?row.name():row.code()!=null&&!row.code().isBlank()?row.code():
            (row.id()==null?"ID не записан":"#"+row.id())+" · наименование не записано";
        return (row.action()==FieldHistory.Action.INSERT?"+ ":row.action()==FieldHistory.Action.DELETE?"− ":row.action()==null?"? ":"")+text
            +(row.nameTruncated()||row.codeTruncated()?" [сокращено]":"");
    }
    static String display(FieldHistoryDetails.Value value){
        String text=switch(value.kind()){
            case ABSENT->"Не существовало";case NULL->"Не задано";case EMPTY->"Пустая строка";case MASKED->"Скрыто маской";
            case UNAVAILABLE->"Не записано";
            case SCALAR->value.text()==null?"Не записано":value.text();
            case REFERENCE->{
                var ref=value.reference();
                if(ref==null)yield value.text()==null?"Ссылка: представление не записано":value.text();
                if(ref.name()!=null&&!ref.name().isBlank())yield (ref.code()==null||ref.code().isBlank()?"":ref.code()+" · ")+ref.name();
                if(!Boolean.FALSE.equals(ref.loaded())&&value.text()!=null&&!value.text().isBlank()&&!Objects.equals(value.text(),ref.id()))yield value.text();
                yield (ref.id()==null?"ID ссылки не записан":"#"+ref.id())+" · представление не записано";
            }
        };
        return text+(value.truncated()?" [сокращено при записи/чтении]":"");
    }
    private static String suffix(Long value){return value==null?"":": "+value;}
    private static String number(Long value){return value==null?"неизвестно":value.toString();}
    private static String clean(String value){return value==null?"":value;}
    private static VerticalLayout area(){var result=new VerticalLayout();result.setSizeFull();result.setPadding(false);result.setSpacing(false);result.getStyle().set("min-height","0").set("min-width","0");return result;}
    private record SectionView(FieldHistoryDetails.Section section,String title){}
    record Entry(String key,String rowKey,String rowId,String line,String name,String field,String path,String before,String after,boolean service,
                 FieldHistory.Action action,FieldHistoryDetails.Value oldValue,FieldHistoryDetails.Value newValue){}
    private record FilterState(TextFilter.FilterMode mode,String text){}
    private record SortState(String key,SortDirection direction){}
    private record PageState(Map<String,FilterState> filters,Map<String,Boolean> visible,List<SortState> sort,boolean service,DiagnosticsState.Viewport viewport){
        static PageState empty(){return new PageState(Map.of(),Map.of(),List.of(),false,DiagnosticsState.Viewport.START);}
    }
    private final class Page extends VerticalLayout {
        private final String key;
        private final List<Entry> all;
        private final boolean rows,hasNumbers;
        private String count="";
        private final Span limits=new Span();
        private final Checkbox service=new Checkbox("Служебные изменения");
        private final Button full=new Button("Полные значения");
        private final Map<String,TextFilter<Entry>> filters=new LinkedHashMap<>();
        private final Map<String,String> titles=new LinkedHashMap<>();
        private DetailsGrid grid;
        private DiagnosticsState.Viewport viewport=DiagnosticsState.Viewport.START;
        Page(String key,PageState saved){
            this.key=key;all=entries(key);rows=!key.equals(FIELDS);
            hasNumbers=rows&&sections.get(key).section().changes().stream().anyMatch(r->r.lineNumber()!=null&&!r.lineNumber().isBlank());
            setSizeFull();setPadding(false);setSpacing(false);addClassName("tl-history-page");
            service.setValue(saved.service());service.setTooltipText("Показать сохранённые строки изменений версии, ID и полей аудита в этом событии. Видимость колонок задаётся в меню «Колонки».");
            service.setVisible(all.stream().anyMatch(Entry::service));
            var technical=new com.vaadin.flow.component.menubar.MenuBar();
            technical.addThemeVariants(com.vaadin.flow.component.menubar.MenuBarVariant.LUMO_SMALL,com.vaadin.flow.component.menubar.MenuBarVariant.LUMO_TERTIARY);
            var menu=technical.addItem("Колонки").getSubMenu();
            full.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);full.setEnabled(false);
            full.addClickListener(e->grid.getGrid().asSingleSelect().getOptionalValue().ifPresent(HistoryDetailsPanel::openValues));
            var controls=new HorizontalLayout(service,technical,full);controls.setWrap(true);controls.setAlignItems(Alignment.CENTER);controls.setSpacing(false);
            controls.addClassName("tl-history-controls");limits.addClassName("tl-history-meta");limits.getElement().setAttribute("role","status");
            add(controls,limits);build(saved);
            for(var column:grid.getGrid().getColumns()){
                String columnKey=column.getKey();if(columnKey.equals("line")&&!hasNumbers)continue;
                var item=menu.addItem(titles.get(columnKey),event->{
                    var target=grid.getGrid().getColumnByKey(columnKey);target.setVisible(!target.isVisible());
                    event.getSource().setChecked(target.isVisible());
                });item.setCheckable(true);item.setChecked(column.isVisible());
            }
            service.addValueChangeListener(e->{var state=capture();build(new PageState(state.filters(),state.visible(),state.sort(),e.getValue(),state.viewport()));});
        }
        private void build(PageState saved){
            if(grid!=null)remove(grid);filters.clear();titles.clear();full.setEnabled(false);viewport=saved.viewport();
            grid=new DetailsGrid(all.stream().filter(e->saved.service()||!e.service()).toList(),this::updateCount);
            if(rows){column("line","Строка",Entry::line,"75px",hasNumbers,saved);column("name","Наименование",Entry::name,"115px",true,saved);}
            column("field",rows?"Поле":"Реквизит",Entry::field,"100px",true,saved);
            column("before","Было",Entry::before,"110px",true,saved);column("after","Стало",Entry::after,"110px",true,saved);
            column("path","Путь",Entry::path,"230px",false,saved);
            if(rows)column("rowId","ID строки",Entry::rowId,"120px",false,saved);
            grid.build();grid.getGrid().setSelectionMode(Grid.SelectionMode.SINGLE);
            grid.getGrid().addSelectionListener(e->full.setEnabled(e.getFirstSelectedItem().isPresent()));
            grid.getGrid().addItemDoubleClickListener(e->openValues(e.getItem()));
            grid.getGrid().sort(saved.sort().stream().filter(s->grid.getGrid().getColumnByKey(s.key())!=null)
                .map(s->new GridSortOrder<>(grid.getGrid().getColumnByKey(s.key()),s.direction())).toList());
            DiagnosticsViewport.track(grid.getGrid(),v->viewport=v);grid.addAttachListener(e->DiagnosticsViewport.restore(grid.getGrid(),viewport));
            add(grid);setFlexGrow(1,grid);updateCount();
        }
        private void column(String key,String title,com.vaadin.flow.function.ValueProvider<Entry,String> value,String width,boolean defaultVisible,PageState saved){
            titles.put(key,title);
            var column=grid.addColumn(key,title,value).setAutoWidth(false).setWidth(width).setResizable(true).setFlexGrow(key.equals("line")?0:1);
            // Text renderers only: saved content never becomes HTML. Full text is in a separate read-only dialog.
            column.setRenderer(new com.vaadin.flow.data.renderer.ComponentRenderer<>(entry->{
                String text=value.apply(entry);int end=139;
                if(text.length()>140&&Character.isHighSurrogate(text.charAt(end-1)))end--;
                var span=new Span(text.length()>140?text.substring(0,end)+"…":text);
                span.addClassName("tl-history-cell");
                span.setTitle(text.length()>140?"Ячейка сокращена для просмотра. Выберите строку → «Полные значения».":text);
                return span;
            }));
            column.setVisible(!(key.equals("line")&&!hasNumbers)&&saved.visible().getOrDefault(key,defaultVisible));
            var filter=new TextFilter<Entry>();filter.getTextField().setMaxLength(512);
            filter.getTextField().getStyle().set("min-width","0");
            filter.getTextField().getElement().setAttribute("aria-label","Фильтр: "+title);
            var previous=saved.filters().get(key);if(previous!=null){filter.getModeSelect().setValue(previous.mode());filter.getTextField().setValue(previous.text());}
            filters.put(key,filter);grid.addFilter(key,key,filter);
        }
        private void updateCount(){
            if(grid==null)return;var filtered=grid.getGrid().getDataProvider().fetch(new Query<>()).toList();
            long fields=filtered.stream().filter(e->e.oldValue()!=null).count();
            long rowsShown=filtered.stream().map(Entry::rowKey).filter(Objects::nonNull).distinct().count();
            long active=filters.values().stream().filter(TextFilter::hasActiveValue).count();
            count="Показано полей: "+fields+(rows?" · строк: "+rowsShown:"")+(active>0?" · фильтров: "+active:"")
                +(filtered.isEmpty()?" · совпадений нет":"");
            String savedInfo;var warnings=new ArrayList<String>();
            if(rows){var section=sections.get(key).section();var c=section.rows();
                savedInfo="Изменённых строк: "+number(c.total())+" · сохранено: "+number(c.stored())
                    +(c.omitted()!=null&&c.omitted()>0?" · не сохранено: "+c.omitted():"")
                    +(section.changes().size()<(c.stored()==null?0:c.stored())?" · прочитана часть сохранённых строк":"")
                    +(section.changes().isEmpty()?" · поля строк не записаны":"");
                if(c.omitted()!=null&&c.omitted()>0)warnings.add("Сохранено строк: "+number(c.stored())+" из "+number(c.total())+" · не сохранено: "+c.omitted());
                if(section.changes().size()<(c.stored()==null?0:c.stored()))warnings.add("Прочитана часть сохранённых строк");
                if(section.changes().isEmpty())warnings.add("Поля строк не записаны");
            }else {
                savedInfo="Сохранено изменений полей: "+snapshot.fields().size();
                if(snapshot.fields().isEmpty())warnings.add("Изменения полей записи не сохранены. Сведения о строках доступны во вкладках разделов.");
            }
            if(filtered.isEmpty()&&!all.isEmpty())warnings.add("Нет совпадений. Проверьте фильтры"+(service.isVisible()?" и показ служебных полей":"")+".");
            limits.setText(String.join(" · ",warnings));limits.setVisible(!warnings.isEmpty());
            String tooltip=(rows?sections.get(key).title():"Реквизиты")+" · "+savedInfo+" · "+count;
            tabKeys.forEach((tab,tabKey)->{if(tabKey.equals(key)){
                tab.getElement().setAttribute("title",tooltip);
                tab.getChildren().forEach(label->label.getElement().setAttribute("title",tooltip));
            }});
        }
        PageState capture(){
            var savedFilters=new LinkedHashMap<String,FilterState>();filters.forEach((key,value)->savedFilters.put(key,new FilterState(value.getModeSelect().getValue(),value.getTextField().getValue())));
            var visible=new LinkedHashMap<String,Boolean>();grid.getGrid().getColumns().forEach(c->visible.put(c.getKey(),c.isVisible()));
            return new PageState(Map.copyOf(savedFilters),Map.copyOf(visible),grid.getGrid().getSortOrder().stream().map(s->new SortState(s.getSorted().getKey(),s.getDirection())).toList(),service.getValue(),viewport);
        }
    }
    private static final class DetailsGrid extends InMemoryFilterGrid<Entry>{
        private final Runnable changed;
        DetailsGrid(List<Entry> entries,Runnable changed){super(Entry.class,entries);this.changed=changed;setSizeFull();setCompact(true);setVisualFilterButtonVisible(false);setConditionalFormatButtonVisible(false);addClassName("tl-history-grid");getGrid().setPageSize(50);}
        @Override protected void onFilterChanged(){super.onFilterChanged();if(changed!=null)changed.run();}
    }
    private static void openValues(Entry entry){
        var dialog=new Dialog();dialog.addClassName("tl-history-value-dialog");dialog.setHeaderTitle(entry.field()+" · "+entry.path());dialog.setWidth("min(1000px, 95vw)");dialog.setHeight("min(650px, 90vh)");
        var before=valueArea("Было",entry.before(),entry.oldValue());var after=valueArea("Стало",entry.after(),entry.newValue());
        var values=new HorizontalLayout(before,after);values.setSizeFull();values.setFlexGrow(1,before,after);values.addClassName("tl-history-full-values");
        var close=new Button("Закрыть",e->dialog.close());dialog.add(values);dialog.getFooter().add(close);dialog.open();
    }
    private static VerticalLayout valueArea(String label,String text,FieldHistoryDetails.Value value){
        var area=new TextArea(label);area.setValue(text);area.setReadOnly(true);area.setSizeFull();area.getStyle().set("min-height","0");
        var info=new Span(valueInfo(value));info.addClassName("tl-history-meta");
        var copy=new Button("Копировать",e->TelemetryUi.copyText(text));copy.addThemeVariants(ButtonVariant.LUMO_SMALL,ButtonVariant.LUMO_TERTIARY);
        var result=area();result.add(area,info,copy);result.setFlexGrow(1,area);return result;
    }
    private static String valueInfo(FieldHistoryDetails.Value value){
        if(value==null)return "Подробности значения не записаны";
        var parts=new ArrayList<String>();
        if(value.kind()==FieldHistoryDetails.Kind.UNAVAILABLE)parts.add("Причина: "+switch(clean(value.reason())){case "NOT_RECORDED"->"сведения отсутствуют в снимке";case "UNKNOWN_KIND"->"неизвестный вид значения";default->"значение недоступно в сохранённом снимке";});
        if(value.reference()!=null){var ref=value.reference();parts.add("Тип: "+clean(ref.type())+" · ID: "+clean(ref.id()));if(Boolean.FALSE.equals(ref.loaded()))parts.add("ссылка не была загружена при записи");}
        if(value.truncated())parts.add("Значение сокращено при записи или безопасном чтении"+ (value.originalLength()==null?"":" · исходная длина: "+value.originalLength()));
        return String.join(" · ",parts);
    }
    String selectedSection(){return selectedKey;}
    List<String> sectionKeys(){return List.copyOf(tabKeys.values());}
    Grid<Entry> currentGrid(){return pages.get(selectedKey).grid.getGrid();}
    TextFilter<Entry> filter(String key){return pages.get(selectedKey).filters.get(key);}
    String countText(){return pages.get(selectedKey).count;}
    String noticeText(){return notice.isVisible()?notice.getElement().getAttribute("aria-label"):"";}
    String messageText(){return message.getText();}
    void restoreViewport(){var page=pages.get(selectedKey);if(page!=null)DiagnosticsViewport.restore(page.grid.getGrid(),page.viewport);}
    record State(String selected,boolean expanded,Map<String,PageState> pages){State{pages=Map.copyOf(pages);}}
    State capture(){
        var saved=new LinkedHashMap<>(remembered);pages.forEach((key,page)->saved.put(entity+"/"+key,page.capture()));
        return new State(selectedKey,expanded,saved);
    }
    void restore(State state){
        remembered.clear();remembered.putAll(state.pages());
        if(snapshot!=null){var saved=snapshot;var headerEntity=entity;pages.clear();selectedKey=state.selected();
            // Recreate only presentation state from the already saved snapshot.
            entity=headerEntity;snapshot=saved;select(state.selected());
        }
        setExpanded(state.expanded());restoreViewport();
    }
}
