package org.ip.views.admin;

import java.util.Set;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.dialog.Dialog;
import jakarta.persistence.EntityManagerFactory;
import org.ipro.form.spi.RecordHistoryOpener;
import org.ipro.metadata.ManagedEntityCatalog;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.register.RegisterRegistry;
import org.ipro.telemetry.api.FieldAuditPolicy;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.OperationJournal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Application adapter. Each invocation owns a new dialog and the shared history lane. */
@Component
public final class CardHistoryOpener implements RecordHistoryOpener {
    private final Set<Class<?>> mapped;
    private final HistoryLabels labels;
    private final ObjectProvider<FieldHistory> histories;
    private final ObjectProvider<FieldAuditPolicy> policies;
    private final ObjectProvider<RegisterRegistry> registers;
    private final ObjectProvider<OperationJournal> operations;
    private final TracePanel.ContextFactory traceContexts;
    private final int n1Threshold;

    public CardHistoryOpener(ManagedEntityCatalog catalog, EntityManagerFactory factory,
                            ObjectProvider<FieldHistory> histories, ObjectProvider<FieldAuditPolicy> policies,
                            ObjectProvider<RegisterRegistry> registers, ObjectProvider<OperationJournal> operations,
                            TracePanel.ContextFactory traceContexts,
                            @Value("${ipro.telemetry.n1-threshold:5}") int n1Threshold) {
        this.mapped=Set.copyOf(catalog.managedEntityClasses());this.labels=HistoryLabels.from(factory);
        this.histories=histories;this.policies=policies;this.registers=registers;
        this.operations=operations;this.traceContexts=traceContexts;this.n1Threshold=n1Threshold;
    }

    @Override public boolean supports(Class<?> type) {
        if(type==null||!mapped.contains(type)||type.isAnnotationPresent(TableSectionMetadata.class)
                ||histories.getIfAvailable()==null)return false;
        // Writers persist simple names. Ambiguous names must not join different entity histories.
        if(mapped.stream().filter(candidate->candidate.getSimpleName().equals(type.getSimpleName())).count()!=1)return false;
        var policy=policies.getIfAvailable();
        if(policy!=null&&policy.captures(type))return true;
        var registry=registers.getIfAvailable();
        return registry!=null&&registry.find(type).map(d->d.keyChangeAllowed()||d.keyWriteAllowed()).orElse(false);
    }

    @Override public void open(Class<?> type,Long id) {
        requireAdmin();
        if(UI.getCurrent()==null)throw new IllegalStateException("History requires an active UI");
        createDialog(type,id).open();
    }

    Dialog createDialog(Class<?> type,Long id) {
        requireAdmin();
        if(id==null||id<1||!supports(type))throw new IllegalArgumentException("Unsupported saved history key");
        var actions=traceContexts.create();
        var navigation=new HistoryNavigation(operations.getIfAvailable(),null,null,n1Threshold,actions);
        var workspace=new HistoryWorkspace(histories.getObject(),new DiagnosticsState(),labels,navigation);
        workspace.openRecord(new DiagnosticsState.HistoryRecord(type.getSimpleName(),Long.toString(id)));
        var dialog=new Dialog();dialog.setHeaderTitle("История изменений · "+labels.entity(type.getSimpleName())+" #"+id);
        dialog.addClassName("tl-history-dialog");
        dialog.setModal(true);dialog.setCloseOnOutsideClick(false);dialog.setCloseOnEsc(true);
        dialog.setWidth("min(1280px,96vw)");dialog.setHeight("min(850px,92vh)");
        dialog.add(workspace);dialog.getFooter().add(new Button("Закрыть",e->dialog.close()));
        return dialog;
    }

    private static void requireAdmin() {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth==null||!auth.isAuthenticated()||auth.getAuthorities().stream().noneMatch(a->"ROLE_ADMIN".equals(a.getAuthority())))
            throw new AccessDeniedException("История изменений доступна только администратору.");
    }
}
