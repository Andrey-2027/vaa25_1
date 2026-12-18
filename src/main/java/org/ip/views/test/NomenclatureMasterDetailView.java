package org.ip.views.test;

import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.BeforeLeaveEvent;
import com.vaadin.flow.router.BeforeLeaveObserver;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.PermitAll;
import org.ip.model.Nomenclature;
import org.ipro.form.coordinator.FormNavigator;
import org.ipro.form.coordinator.MasterDetailForm;

/** Explicit EF1 pilot; existing navigation/menu and normal Nomenclature lists remain unchanged. */
@Route("test/nomenclature-master-detail")
@PageTitle("Номенклатура — список и карточка")
@PermitAll
public class NomenclatureMasterDetailView extends VerticalLayout implements BeforeLeaveObserver {
    private final MasterDetailForm<Nomenclature> forms;
    public NomenclatureMasterDetailView(FormNavigator navigator) {
        forms = navigator.createMasterDetail(Nomenclature.class); setSizeFull(); setPadding(false); add(forms);
    }
    @Override public void beforeLeave(BeforeLeaveEvent event) {
        var navigation = event.postpone();
        forms.beforeClose(() -> { forms.dispose(); navigation.proceed(); });
    }
}
