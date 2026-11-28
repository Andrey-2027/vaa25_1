package org.ip.probe.permissionsaccept;

import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import org.ip.application.access.*;
import org.ip.model.*;
import org.ip.persistence.access.PermissionScopePageService;
import org.ipro.data.EntityDataAccess;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionTemplate;

/** Full application on a disposable database, never the owner's working database. */
public final class PermissionsAcceptanceApplication {
    private static final Path OUTPUT = Path.of("outputs/permissions-z/browser-acceptance");
    public static void main(String[] args) throws Exception {
        String url = System.getenv("PERMISSIONS_ACCEPTANCE_URL");
        if (url == null || !url.matches("jdbc:postgresql://(localhost|127\\.0\\.0\\.1):[0-9]+/permissions_accept_[a-z0-9_]+"))
            throw new IllegalArgumentException("A disposable local database is required");
        Files.createDirectories(OUTPUT); Files.deleteIfExists(OUTPUT.resolve("stop"));
        Files.deleteIfExists(OUTPUT.resolve("command")); Files.deleteIfExists(OUTPUT.resolve("result.json"));
        var properties = new HashMap<String, Object>();
        properties.put("spring.datasource.url", url);
        properties.put("spring.datasource.username", System.getenv("PERMISSIONS_ACCEPTANCE_USER"));
        properties.put("spring.datasource.password", System.getenv("PERMISSIONS_ACCEPTANCE_PASSWORD"));
        properties.put("spring.datasource.hikari.jdbc-url", url);
        properties.put("spring.datasource.hikari.username", System.getenv("PERMISSIONS_ACCEPTANCE_USER"));
        properties.put("spring.datasource.hikari.password", System.getenv("PERMISSIONS_ACCEPTANCE_PASSWORD"));
        properties.put("spring.datasource.driver-class-name", "org.postgresql.Driver");
        properties.put("spring.jpa.database-platform", "org.hibernate.dialect.PostgreSQLDialect");
        properties.put("spring.jpa.hibernate.ddl-auto", "create-drop");
        properties.put("spring.jpa.properties.hibernate.hbm2ddl.auto", "create-drop");
        properties.put("spring.sql.init.mode", "never");
        properties.put("server.address", "127.0.0.1"); properties.put("server.port", "18087");
        properties.put("server.servlet.session.cookie.name", "RLS_ACCEPTANCE_SESSION");
        properties.put("app.demo-data.enabled", "false"); properties.put("app.security-baseline.enabled", "false");
        properties.put("vaadin.launch-browser", "false"); properties.put("vaadin.nodeFolder", "C:/Program Files/nodejs");
        var application = new SpringApplication(org.ip.Application.class);
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
            .addFirst(new MapPropertySource("disposable-permissions-acceptance", properties)));
        try (var context = application.run()) {
            var jdbc = context.getBean(JdbcTemplate.class);
            var strategy = context.getBean(SecurityContextHolderStrategy.class);
            var tx = new TransactionTemplate(context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
            String hash = context.getBean(PasswordEncoder.class).encode("AcceptanceFixture2026!");
            tx.executeWithoutResult(status -> {
                jdbc.update("insert into role(name,version) values ('ADMIN',0),('ACCEPT_OPERATOR',0)");
                jdbc.update("insert into app_user(username,password,enabled,version) values ('accept_admin',?,true,0),('accept_operator',?,true,0)", hash, hash);
                jdbc.update("insert into user_role(user_id,role_id) select u.id,r.id from app_user u cross join role r where (u.username='accept_admin' and r.name='ADMIN') or (u.username='accept_operator' and r.name='ACCEPT_OPERATOR')");
                jdbc.update("insert into branch(code,name,version) values ('A','Acceptance branch A',0),('B','Acceptance branch B',0)");
                jdbc.update("insert into journal(code,name,version) values ('J-A','Acceptance journal A',0),('J-B','Acceptance journal B',0)");
                jdbc.update("insert into workshop(code,name,branch_id,version) select 'W-'||code,'Workshop '||code,id,0 from branch");
                jdbc.update("insert into receiving_document(number,date,journal_id,receiving_workshop_id,transferring_workshop_id,version) values ('ACCEPT-DOC',?,(select id from journal where code='J-A'),(select id from workshop where code='W-A'),(select id from workshop where code='W-B'),0)", LocalDate.of(2026,11,24));
                jdbc.update("insert into unit_of_measurement(code,short_code,name,version) values ('ACCEPT','acpt','Acceptance unit',0)");
                jdbc.update("insert into nomenclature(code,name,unit_id,version) select 'ACCEPT-NOM','Acceptance nomenclature',id,0 from unit_of_measurement where code='ACCEPT'");
                jdbc.update("insert into receiving_document_item(document_id,nomenclature_id,line_number,quantity,version) select d.id,n.id,1,1,0 from receiving_document d cross join nomenclature n where d.number='ACCEPT-DOC' and n.code='ACCEPT-NOM'");
            });
            authenticate(strategy, "accept_admin", "ADMIN");
            var catalog = context.getBean(PermissionCatalogService.class).catalog();
            var keys = new HashSet<>(catalog.representedKeys()); keys.add("*");
            tx.executeWithoutResult(status -> keys.forEach(key -> jdbc.update(
                "insert into access_grant(subject_type,subject_key,dimension,can_read,can_update,can_delete,version) values ('USER','accept_admin',?,true,true,true,0)", key)));
            jdbc.execute("create unique index if not exists ux_access_grant_subject_address on access_grant(subject_type,subject_key,dimension,dimension_value_id) nulls not distinct");
            strategy.clearContext(); SecurityContextHolder.clearContext();
            Files.writeString(OUTPUT.resolve("ready"), "http://localhost:18087\nhttp://127.0.0.1:18087\n");
            System.out.println("PERMISSIONS_ACCEPTANCE_READY: isolated full application on port 18087");
            var data = context.getBean(EntityDataAccess.class);
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            while (!Files.exists(OUTPUT.resolve("stop"))) {
                var command = OUTPUT.resolve("command");
                if (Files.exists(command)) {
                    String action = Files.readString(command).strip(); Files.delete(command);
                    var result = new LinkedHashMap<String, Object>();
                    authenticate(strategy, "accept_operator", "ACCEPT_OPERATOR");
                    try {
                        if (action.equals("crud")) {
                            var created = data.create(AccountingType.class, new AccountingType("CANONICAL", "Created by canonical owner"));
                            created.setName("Updated by canonical owner");
                            var updated = data.update(AccountingType.class, created);
                            data.delete(AccountingType.class, updated.getId());
                            result.put("crud", "create/update/delete passed");
                        } else if (action.equals("probe")) {
                            probe(result, "branches", () -> data.list(Branch.class,null,PageRequest.of(0,50)).getTotalElements());
                            probe(result, "documents", () -> data.list(ReceivingDocument.class,null,PageRequest.of(0,50)).getTotalElements());
                            probe(result, "accountingTypes", () -> data.list(AccountingType.class,null,PageRequest.of(0,50)).getTotalElements());
                        } else if (action.equals("performance")) {
                            authenticate(strategy, "accept_admin", "ADMIN");
                            var pages = context.getBean(PermissionScopePageService.class);
                            var subject = new SubjectRef.Identity(org.ipro.rls.AccessGrant.SubjectType.ROLE,
                                jdbc.queryForObject("select id from role where name='ACCEPT_OPERATOR'",Long.class));
                            var statistics = context.getBean(jakarta.persistence.EntityManagerFactory.class)
                                .unwrap(org.hibernate.SessionFactory.class).getStatistics();
                            statistics.setStatisticsEnabled(true);
                            for (int size : List.of(4200,50000)) {
                                tx.executeWithoutResult(status -> {
                                    jdbc.update("delete from branch where code like 'PERF-%'");
                                    jdbc.update("insert into branch(code,name,version) select 'PERF-'||lpad(i::text,5,'0'),'Performance branch '||i,0 from generate_series(1,?) i",size);
                                });
                                statistics.clear(); long start = System.nanoTime();
                                var page = pages.page(subject,"BRANCH",new PermissionScopePageService.Query(0,50,"PERF-","",false,"code",false,Map.of()));
                                var measurement = new LinkedHashMap<String,Object>();
                                measurement.put("elapsedMs",(System.nanoTime()-start)/1_000_000d);
                                measurement.put("total",page.total()); measurement.put("rows",page.values().size());
                                measurement.put("cells",page.permissions().cells().size()); measurement.put("sql",statistics.getPrepareStatementCount());
                                var queries = new ArrayList<Map<String,Object>>();
                                for (String query : statistics.getQueries()) {
                                    var stats = statistics.getQueryStatistics(query);
                                    queries.add(Map.of("query",query,"milliseconds",stats.getExecutionTotalTime(),"executions",stats.getExecutionCount()));
                                }
                                measurement.put("queries",queries); result.put(Integer.toString(size),measurement);
                            }
                        } else throw new IllegalArgumentException("Unknown acceptance command");
                    } catch (Exception failure) { result.put("error",failure.getClass().getName()); result.put("message",Objects.toString(failure.getMessage(),"")); }
                    finally { strategy.clearContext(); SecurityContextHolder.clearContext(); }
                    Files.writeString(OUTPUT.resolve("result.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(result));
                }
                Thread.sleep(250);
            }
        } finally { Files.deleteIfExists(OUTPUT.resolve("ready")); }
    }
    private static void probe(Map<String,Object> result, String key, java.util.concurrent.Callable<Object> read) {
        try { result.put(key,read.call()); } catch (Exception denied) { result.put(key,denied.getClass().getSimpleName()); }
    }
    private static void authenticate(SecurityContextHolderStrategy strategy,String user,String role) {
        var security = strategy.createEmptyContext();
        security.setAuthentication(new UsernamePasswordAuthenticationToken(user,"fixture",List.of(new SimpleGrantedAuthority("ROLE_"+role))));
        strategy.setContext(security); SecurityContextHolder.setContext(security);
    }
}
