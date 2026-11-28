package org.ip.application.access;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Map;
import org.ip.model.Role;
import org.ipro.rls.AccessGrant;
import org.ipro.rls.c5.C5PermissionKeys;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.*;

/** Observes the real AFTER_COMMIT audit listener across independent transactions. */
public class PermissionCommitZ6IT extends PermissionSubjectSupport {
    @Autowired PermissionPatchService writer;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @Test void auditIsPublishedOnlyAfterCommitAndNeverForRolledBackWrites() {
        var tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Long id = tx.execute(status -> {
            var role = new Role(); role.setName("Z6 audit target"); em.persist(role); em.flush(); return role.getId();
        });
        var subject = new SubjectRef(AccessGrant.SubjectType.ROLE, id, "Z6 audit target", "Z6 audit target");
        var address = new PermissionGrantAddress(PermissionBinding.Authority.C5, C5PermissionKeys.entity(Role.class), null);
        var logger = (Logger) LoggerFactory.getLogger(PermissionAuditListener.class);
        var captured = new ListAppender<ILoggingEvent>(); captured.start(); logger.addAppender(captured);
        try {
            tx.executeWithoutResult(status -> {
                writer.save(new PermissionPatch(subject, List.of(new PermissionPatch.Change(address,
                    Map.of(PermissionBinding.Flag.READ, true), List.of()))));
                assertThat(captured.list).isEmpty();
            });
            assertThat(captured.list).hasSize(1);
            assertThat(captured.list.getFirst().getFormattedMessage()).contains("Z6 audit target", "actor=p2-admin");
            var baseline = tx.execute(status -> writer.baseline(subject, address));
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                writer.save(new PermissionPatch(subject, List.of(new PermissionPatch.Change(address,
                    Map.of(PermissionBinding.Flag.READ, false), baseline))));
                throw new IllegalStateException("Rollback after flush");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(captured.list).hasSize(1);
            var remaining = tx.execute(status -> writer.baseline(subject, address));
            assertThat(remaining).isEqualTo(baseline);
        } finally {
            logger.detachAppender(captured); captured.stop();
            tx.executeWithoutResult(status -> {
                repository.findBySubjectTypeAndSubjectKeyAndDimension(subject.type(), subject.subjectKey(), address.key())
                    .forEach(repository::delete);
                repository.flush(); em.remove(em.find(Role.class, id)); em.flush();
            });
        }
    }
}
