package org.ip.views.admin;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import org.ipro.form.link.FormRoute;
import org.ipro.form.link.FormRouteCatalog;
import org.ipro.form.link.FormRouteOpener;
import org.ipro.form.link.OpenResult;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.OperationJournal;
import org.springframework.data.domain.PageRequest;

/** UI navigation uses persisted operation keys and the standard access-checked form opener. */
final class HistoryNavigation {
    private final OperationJournal operations;
    private final FormRouteCatalog routes;
    private final FormRouteOpener opener;
    private final int n1Threshold;
    private final TraceActions.Context traceActions;
    HistoryNavigation(OperationJournal operations,FormRouteCatalog routes,FormRouteOpener opener,int n1Threshold,TraceActions.Context traceActions){
        this.operations=operations;this.routes=routes;this.opener=opener;this.n1Threshold=n1Threshold;this.traceActions=traceActions;
    }
    void operation(FieldHistory.Row row,Runnable back){
        try{
            if(row.operationId()!=null){
                var key=new OperationJournal.Key(row.operationId(),row.instanceId(),row.runId(),null);
                var details=operations.details(key,PageRequest.of(0,50));
                if(details.isEmpty()){notice("Операция по сохранённому ключу больше недоступна.",back);return;}
                OperationDetailsView.openSaved(operations,details.get(),n1Threshold,traceActions).ifPresent(dialog->dialog.addOpenedChangeListener(e->{if(!e.isOpened())back.run();}));return;
            }
            if(row.traceId()==null){notice("Связь с операцией не сохранена.",back);return;}
            candidates(row.traceId(),0,back);
        }catch(RuntimeException failure){notice(failure instanceof org.springframework.security.access.AccessDeniedException?"Недостаточно прав для просмотра операции.":"Не удалось загрузить операцию. Повторите попытку.",back);}
    }
    private void candidates(String trace,int page,Runnable back){
        var result=operations.search(new OperationJournal.Filter(null,null,OperationJournal.Mode.ALL,null,null,null,null,null,null,null,false,null,trace),PageRequest.of(page,20));
        if(result.isEmpty()){notice("Операции с сохранённым Trace ID не найдены.",back);return;}
        var dialog=new Dialog();dialog.setHeaderTitle("Операции по Trace ID");dialog.setWidth("min(760px,95vw)");dialog.setMaxHeight("90vh");
        boolean[] navigating={false};dialog.addOpenedChangeListener(e->{if(!e.isOpened()&&!navigating[0])back.run();});
        var body=new VerticalLayout(new Span("Точная связь не сохранена. Найдено кандидатов: "+result.getTotalElements()+". Выберите операцию."));body.setPadding(false);body.setSpacing(false);
        for(var candidate:result){var button=new Button(TelemetryUi.formatTime(candidate.startedAt())+" · "+DiagnosticsNames.operation(candidate.operation())+" · "+String.valueOf(candidate.user())+" · №"+candidate.primaryEventId(),e->{navigating[0]=true;dialog.close();show(candidate,back);});button.setWidthFull();button.setTooltipText("operationId: "+candidate.key().operationId()+" · instance: "+candidate.key().instanceId()+" · run: "+candidate.key().runId());body.add(button);}
        if(result.hasPrevious())body.add(new Button("Предыдущие",e->{navigating[0]=true;dialog.close();try{candidates(trace,page-1,back);}catch(RuntimeException failure){notice("Не удалось загрузить кандидатов.",back);}}));
        if(result.hasNext())body.add(new Button("Следующие",e->{navigating[0]=true;dialog.close();try{candidates(trace,page+1,back);}catch(RuntimeException failure){notice("Не удалось загрузить кандидатов.",back);}}));
        dialog.add(body);dialog.getFooter().add(new Button("Закрыть",e->dialog.close()));dialog.open();
    }
    private void show(OperationJournal.Row row,Runnable back){
        try{var opened=OperationDetailsView.openOperation(operations,row,n1Threshold,traceActions);
            if(opened.isEmpty())back.run();else opened.get().addOpenedChangeListener(e->{if(!e.isOpened())back.run();});
        }catch(RuntimeException failure){notice("Не удалось открыть выбранную операцию.",back);}
    }
    String record(FieldHistory.Row row){
        if(routes==null||opener==null)return "Открытие карточек в этом представлении недоступно.";
        var matches=routes.all().stream().filter(route->{var type=route.entityClass();var entity=type.getAnnotation(jakarta.persistence.Entity.class);
            return type.getSimpleName().equals(row.entity())||entity!=null&&!entity.name().isBlank()&&entity.name().equals(row.entity());}).toList();
        if(matches.size()!=1)return "Для типа записи нет однозначной опубликованной карточки.";
        try{long id=Long.parseLong(row.entityId());if(id<1)return "Формат ID не поддерживается карточкой записи.";
            var result=opener.open(FormRoute.record(matches.getFirst().entityKey(),id));
            return result instanceof OpenResult.Opened?"":result.message();
        }catch(NumberFormatException failure){return "Формат ID не поддерживается карточкой записи.";}
        catch(RuntimeException failure){return failure instanceof org.springframework.security.access.AccessDeniedException?"Недостаточно прав для открытия записи.":"Не удалось открыть карточку записи. Повторите попытку.";}
    }
    private static void notice(String text,Runnable back){var dialog=new Dialog();dialog.add(new Span(text));dialog.getFooter().add(new Button("Закрыть",e->dialog.close()));dialog.addOpenedChangeListener(e->{if(!e.isOpened())back.run();});dialog.open();}
}
