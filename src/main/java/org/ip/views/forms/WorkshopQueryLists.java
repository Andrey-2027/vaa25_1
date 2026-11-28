package org.ip.views.forms;

import org.ip.model.Workshop;
import org.ipro.filtergrid.projection.ProjectionExecutionMode;
import org.ipro.filtergrid.projection.QueryProvenance;
import org.ipro.metadata.ColumnPath;
import org.ipro.metadata.GridViewState;
import org.ipro.query.list.QueryListDeclaration;
import org.ipro.query.list.QueryListDefinition;
import org.ipro.query.model.QueryDefinition;
import org.ipro.query.model.QueryParameter;
import org.ipro.query.model.QueryParameterKind;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class WorkshopQueryLists {
    public static final String RECEIPTS = "workshop.receipts-by-nomenclature";
    @Bean
    QueryListDeclaration workshopReceiptsByNomenclature() {
        var query = new QueryDefinition("""
                select i.nomenclature.id as nomenclature, i.nomenclature.name as name, sum(i.quantity) as quantity
                from ReceivingDocumentItem i join ReceivingDocument d on i.document.id = d.id
                where d.receivingWorkshop = :workshop
                group by i.nomenclature.id, i.nomenclature.name
                """, null, null, null, List.of(QueryParameter.required("workshop")
                        .withKind(QueryParameterKind.ENTITY).withEntityClass(Workshop.class.getName())));
        var layout = new GridViewState(List.of(new ColumnPath.Spec("name", "Номенклатура"),
                new ColumnPath.Spec("quantity", "Количество")), List.of(), null, null,
                Map.of("query.hidden", "nomenclature", "query.totals", "quantity:SUM"));
        var definition = new QueryListDefinition(RECEIPTS, "Поступление по номенклатуре", query, layout,
                ProjectionExecutionMode.LAZY, null, Set.of(), QueryProvenance.DECLARED);
        return new QueryListDeclaration() {
            @Override public QueryListDefinition definition() { return definition; }
            @Override public Map<String, GridViewState> variants() { return Map.of("by-workshop", layout); }
        };
    }
}
