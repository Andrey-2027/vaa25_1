package org.ip.application.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.ip.config.DataInitializer;
import org.ip.model.*;
import org.ip.repository.UnitOfMeasurementRepository;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.data.EntityDataAccess;
import org.ipro.events.EventSource;
import org.ipro.rls.AccessGrantRepository;
import org.ipro.rls.RlsTestFixture;
import org.ipro.telemetry.api.FieldHistory;
import org.ipro.telemetry.api.FieldHistoryDetailsReader;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** The same UI aggregate boundary and draft input as the card, with real lifecycle, commit and audit writer. */
@SpringBootTest(classes=org.ip.Application.class, properties={
    "ipro.telemetry.enabled=true", "ipro.telemetry.field-audit.entities=Nomenclature",
    "spring.jpa.properties.hibernate.integrator_provider=org.ipro.telemetry.core.FieldAuditIntegratorProvider"})
class NomenclatureHistorySectionsIT {
    @MockitoBean DataInitializer dataInitializer;
    @Autowired MetadataDrivenAggregateSaveService aggregates;
    @Autowired EntityDataAccess access;
    @Autowired AccessGrantRepository grants;
    @Autowired UnitOfMeasurementRepository units;
    @Autowired FieldHistory history;
    @Autowired javax.sql.DataSource source;

    @Test void uiAggregateCaptureKeepsOrdinaryAttributeSectionAndSearchableSavedName() throws Exception {
        // Hibernate creates tables, while JSON search functions are installed by the reviewed DDL.
        try(var connection=source.getConnection()){
            if(connection.getMetaData().getDatabaseProductName().equals("H2"))
                org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.FileSystemResource("scripts/telemetry-history-search-h2.sql"));
        }
        String suffix=UUID.randomUUID().toString().substring(0,8),name="Цвет "+suffix;
        RlsTestFixture.runAsSuperuser(grants,()->{
            String username=SecurityContextHolder.getContext().getAuthentication().getName();
            RlsTestFixture.grantC5EntityRead(grants,username,Nomenclature.class,AttributeType.class,Workshop.class);
            var type=access.create(AttributeType.class,new AttributeType("COLOR-"+suffix,name,AttributeValueType.STRING));
            var unit=units.save(new UnitOfMeasurement("u"+suffix,"Unit "+suffix,"U"+suffix));
            var draft=new NomAttributeValue();draft.setAttrType(type);draft.setEnteredValue(" Красный ");
            var result=aggregates.save(new Nomenclature("N-"+suffix,"Nom "+suffix,unit),
                List.of(MetadataDrivenAggregateSaveService.SectionInput.attached(NomAttributeValue.class,List.of(draft))),EventSource.UI);
            type.setName("Later name "+suffix);access.update(AttributeType.class,type);
            // Reading diagnostics is separately administrator-only, even for an aggregate superuser.
            var previous=SecurityContextHolder.getContext();
            try {
                var admin=SecurityContextHolder.createEmptyContext();
                admin.setAuthentication(new UsernamePasswordAuthenticationToken("history-admin","unused",List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                SecurityContextHolder.setContext(admin);
                var filter=new FieldHistory.Filter(null,null,"Nomenclature",result.aggregate().getId().toString(),null,Set.of(),null,null,null,null,name,null);
                var events=history.search(filter,PageRequest.of(0,20));
                assertThat(events.getContent()).as("saved row name participates in quick search").hasSize(1);
                var event=events.getContent().get(0);var saved=history.details(event.id()).orElseThrow();
                var details=FieldHistoryDetailsReader.read(saved);
                assertThat(details.sections()).singleElement().satisfies(section->{
                    assertThat(section.path()).isEqualTo("NomAttributeValue");
                    assertThat(section.rows().added()).isEqualTo(1);
                    assertThat(section.changes()).singleElement().satisfies(row->{
                        assertThat(row.name()).isEqualTo(name);assertThat(row.lineNumber()).isNull();
                        assertThat(row.changes()).extracting(f->f.path()).contains("NomAttributeValue.attrType","NomAttributeValue.attrValue");
                        assertThat(row.changes()).anySatisfy(f->assertThat(f.after().text()).contains("Красный"));
                    });
                });
                var summary=history.summaries(List.of(event.id())).get(event.id());
                assertThat(summary.sections()).singleElement().satisfies(section->{
                    assertThat(section.path()).isEqualTo("NomAttributeValue");
                    assertThat(section.rows()).isEqualTo(details.sections().get(0).rows());
                });
                assertThat(summary.toString()).doesNotContain(name,"Красный");
            }finally{SecurityContextHolder.setContext(previous);}
        });
    }
}
