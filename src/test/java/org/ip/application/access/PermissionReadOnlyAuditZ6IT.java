package org.ip.application.access;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import java.util.Map;
import org.ip.model.Branch;
import org.ip.model.Journal;
import org.ip.model.Role;
import org.ip.persistence.access.PermissionScopePageService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

/** No surrounding write transaction: reproduce the real UI's read-only PostgreSQL query. */
@TestPropertySource(properties = {"ipro.telemetry.enabled=true", "ipro.telemetry.db-journal=true"})
public class PermissionReadOnlyAuditZ6IT extends PermissionIntegrationSupport {
    @Autowired PermissionScopePageService pages;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired SecurityContextHolderStrategy strategy;
    @Autowired JdbcTemplate jdbc;
    @PersistenceContext EntityManager em;

    @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void branchAndJournalPagesStayReadableWhileDurableBypassAuditIsWritten() {
        var context = strategy.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken("z6-readonly-admin", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        strategy.setContext(context); SecurityContextHolder.setContext(context);
        try {
            var subject = new TransactionTemplate(transactions).execute(status -> {
                var role = new Role("Z6 readonly audit"); em.persist(role);
                // Fixture-only SQL: this test exercises the read transaction, not canonical writes.
                jdbc.update("insert into branch (code,name,version) values (?,?,0)", "Z6-RO", "Readonly branch");
                jdbc.update("insert into journal (code,name,version) values (?,?,0)", "Z6-RO", "Readonly journal");
                em.flush(); return SubjectRef.of(role);
            });
            var branches = pages.entitiesWithPatch(subject.identity(), "BRANCH", Branch.class,
                (root, query, cb) -> cb.equal(root.get("code"), "Z6-RO"), PageRequest.of(0, 50), false, Map.of(), null);
            var journals = pages.entitiesWithPatch(subject.identity(), "JOURNAL", Journal.class,
                (root, query, cb) -> cb.equal(root.get("code"), "Z6-RO"), PageRequest.of(0, 50), false, Map.of(), null);
            assertThat(branches.page().getTotalElements()).isEqualTo(1);
            assertThat(branches.page().getContent()).extracting(Branch::getCode).containsExactly("Z6-RO");
            assertThat(journals.page().getTotalElements()).isEqualTo(1);
            assertThat(journals.page().getContent()).extracting(Journal::getCode).containsExactly("Z6-RO");
            Long events = jdbc.queryForObject("select count(*) from operation_log where operation='rls:bypass' and user_id='z6-readonly-admin'", Long.class);
            assertThat(events).isGreaterThanOrEqualTo(2);
        } finally { strategy.clearContext(); SecurityContextHolder.clearContext(); }
    }
}
