package org.ip.views.forms;

import org.ip.model.ReceivingDocument;
import org.ip.model.Workshop;
import org.ipro.form.builder.ListFormCustomization;
import org.ipro.form.builder.ListFormVariants;
import org.ipro.metadata.annotation.FormConfigurationFor;
import org.springframework.stereotype.Component;

/** FQ-10 pilot: both detail lists follow the currently selected workshop. */
@Component
@FormConfigurationFor(Workshop.class)
public class WorkshopListFormConfig implements ListFormCustomization {
    @Override public Class<?> entityClass() { return Workshop.class; }
    @Override public void configure(ListFormVariants variants) {
        variants.detail(l -> l.of(l.tabs("workshop-detail").add(
                l.tab("incoming").setTitle("Входящие накладные").add(
                        l.list("incoming-list", ReceivingDocument.class)
                                .setVariant(ReceivingDocumentListFormConfig.WORKSHOP_DETAIL_INCOMING)
                                .setFilter("receivingWorkshop", l.current())),
                l.tab("receipts").setTitle("Поступление по номенклатуре").add(
                        l.queryList("receipts-list", WorkshopQueryLists.RECEIPTS)
                                .setVariant("by-workshop").setParameter("workshop", l.current())))));
    }
}
