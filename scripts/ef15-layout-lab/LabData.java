package org.ip.lg00;

import org.ip.model.*;
import org.ipro.crud.MetadataDrivenAggregateSaveService;
import org.ipro.crud.ServiceLocator;
import org.ipro.events.EventSource;
import org.ipro.identity.IdentifiableEntity;
import org.ipro.rls.AccessGrant;
import org.ipro.rls.AccessGrantRepository;
import org.ipro.rls.c5.C5PermissionKeys;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.ipro.crud.MetadataDrivenAggregateSaveService.SectionInput.attached;

/** Only IDs survive seeding. Each opening reloads the same saved aggregates through FormNavigator. */
@Component
@Profile("layout-lab & test & !prod")
public final class LabData implements ApplicationRunner {
    private final DataSource database;
    private final AccessGrantRepository grants;
    private final ServiceLocator services;
    private final MetadataDrivenAggregateSaveService writer;
    private volatile Records records;

    record Records(Long workshop, Long receipt, Long spec) {}

    public LabData(DataSource database, AccessGrantRepository grants, ServiceLocator services,
                   MetadataDrivenAggregateSaveService writer) {
        this.database = database;
        this.grants = grants;
        this.services = services;
        this.writer = writer;
    }

    Records records() {
        if (records == null) throw new IllegalStateException("Данные стенда ещё не загружены");
        return records;
    }

    @Override public void run(ApplicationArguments args) throws Exception {
        try (var connection = database.getConnection()) {
            if (!"jdbc:h2:mem:ef15_layout_lab".equals(connection.getMetaData().getURL().split(";")[0]))
                throw new IllegalStateException("LG-00 requires its own in-memory H2 database");
        }
        // Scope row access and C5 operations to the disposable test database and the demo login.
        grant("*");
        for (Class<?> type : List.of(Branch.class, Journal.class, Workshop.class, UnitOfMeasurement.class,
                Nomenclature.class, NomAttributeValue.class, NomSklAttribute.class, Oper.class, ReceivingDocument.class,
                ReceivingDocumentItem.class, PrdSpec.class, PrdSpecMtr.class, PrdSpecOper.class))
            grant(C5PermissionKeys.entity(type));
        grants.flush();

        var previous = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("admin", "", List.of()));
        SecurityContextHolder.setContext(context);
        try {
            records = seed();
        } finally {
            SecurityContextHolder.setContext(previous);
        }
        System.out.println("LG-00: http://127.0.0.1:18185/test/layout-lab?look=C&form=receipt");
    }

    private void grant(String dimension) {
        var entry = grants.findBySubjectTypeAndSubjectKeyAndDimensionAndDimensionValueIdIsNull(
            AccessGrant.SubjectType.USER, "admin", dimension).stream().findFirst().orElseGet(AccessGrant::new);
        entry.setSubjectType(AccessGrant.SubjectType.USER);
        entry.setSubjectKey("admin");
        entry.setDimension(dimension);
        entry.setCanRead(true);
        entry.setCanUpdate(true);
        grants.save(entry);
    }

    private <T extends IdentifiableEntity<Long>> T save(Class<T> type, T value) {
        return services.<T, Long>findService(type).save(value);
    }

    private Records seed() {
        var branch = new Branch();
        branch.setCode("Ф01");
        branch.setName("Основное производство");
        branch = save(Branch.class, branch);
        var receiving = new Workshop("СБ-01", "Сборочный цех");
        receiving.setBranch(branch);
        receiving = save(Workshop.class, receiving);
        var sending = new Workshop("ЗГ-02", "Заготовительный цех");
        sending.setBranch(branch);
        sending = save(Workshop.class, sending);

        var journal = new Journal();
        journal.setCode("ПР-01");
        journal.setName("Основное производство");
        journal = save(Journal.class, journal);
        var unit = save(UnitOfMeasurement.class, new UnitOfMeasurement("шт", "Штука", "796"));
        var part = item("М-01", "Втулка направляющая", "Материал", unit);
        var flange = item("М-02", "Фланец стальной", "Материал", unit);
        var ring = item("М-03", "Кольцо уплотнительное", "Материал", unit);
        var product = item("У-01", "Узел направляющий", "Узел", unit);

        var receipt = new ReceivingDocument(null, LocalDate.of(2026, 12, 19), receiving, sending);
        receipt.setJournal(journal);
        var lines = List.of(new ReceivingDocumentItem(part, new BigDecimal("24.00")),
            new ReceivingDocumentItem(flange, new BigDecimal("12.00")),
            new ReceivingDocumentItem(ring, new BigDecimal("48.00")));
        lines.forEach(line -> line.setDocument(receipt));
        var doc = writer.save(receipt, List.of(attached(ReceivingDocumentItem.class, lines)), EventSource.UI).aggregate();

        var spec = new PrdSpec();
        spec.setCodeSpec("СП-0042");
        spec.setNomenclature(product);
        spec.setJournal(journal);
        spec.setDraft("СБ-042.01");
        spec.setComment("Сборка направляющего узла");
        var operation = new Oper();
        operation.setCode("ОП-01");
        operation.setName("Сборка");
        var step = new PrdSpecOper();
        step.setOper(save(Oper.class, operation));
        step.setPrdSpec(spec);
        step.setCeh(receiving);
        step.setRoute("Основной маршрут");
        var materials = List.of(material(spec, part, unit, 2), material(spec, flange, unit, 1),
            material(spec, ring, unit, 4));
        var saved = writer.save(spec, List.of(attached(PrdSpecMtr.class, materials),
            attached(PrdSpecOper.class, List.of(step))), EventSource.UI).aggregate();
        return new Records(receiving.getId(), doc.getId(), saved.getId());
    }

    private Nomenclature item(String code, String name, String type, UnitOfMeasurement unit) {
        var item = new Nomenclature(code, name, unit);
        item.setTypeNom(type);
        return writer.save(item, List.of(attached(NomAttributeValue.class, List.of())), EventSource.UI).aggregate();
    }

    private static PrdSpecMtr material(PrdSpec spec, Nomenclature item, UnitOfMeasurement unit, int quantity) {
        var row = new PrdSpecMtr();
        row.setPrdSpec(spec);
        row.setTypeMtr(0);
        row.setNomenclature(item);
        row.setUnit(unit);
        row.setQt(BigDecimal.valueOf(quantity));
        return row;
    }
}
