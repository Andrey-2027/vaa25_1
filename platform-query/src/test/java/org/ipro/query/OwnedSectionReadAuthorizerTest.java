package org.ipro.query;

import jakarta.persistence.*;
import org.hibernate.cfg.Configuration;
import org.ipro.metadata.annotation.TableSectionMetadata;
import org.ipro.rls.AccessService;
import org.ipro.rls.RlsDimensionRegistry;
import org.ipro.rls.c5.C5PermissionEvaluator;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OwnedSectionReadAuthorizerTest {
    @Entity(name = "Fq9Owner") static class Owner { @Id Long id; }
    @Entity(name = "Fq9Row")
    @TableSectionMetadata(parentEntity = Owner.class, parentField = "owner")
    static class Row { @Id Long id; @ManyToOne Owner owner; }

    @Test void inheritedRowUsesRootPermissionAndStillRequiresItsIdentityJoin() {
        var configuration = new Configuration().addAnnotatedClass(Owner.class).addAnnotatedClass(Row.class);
        configuration.setProperty("hibernate.connection.url", "jdbc:h2:mem:fq9-authorizer");
        configuration.setProperty("hibernate.connection.username", "sa");
        try (var factory = configuration.buildSessionFactory()) {
            var permissions = mock(C5PermissionEvaluator.class);
            when(permissions.isEntityReadPermitted("reader", Owner.class)).thenReturn(true);
            var authorizer = new ReportReadAuthorizer(factory, permissions, () -> "reader", List.of(),
                    mock(AccessService.class), new RlsDimensionRegistry("org.ipro.query"));
            String joined = "select r.id as rowId from Fq9Row r join Fq9Owner p on r.owner.id=p.id";
            assertThat(authorizer.violations(joined, Map.of())).isEmpty();
            verify(permissions, never()).isEntityReadPermitted(anyString(), eq(Row.class));
            assertThat(authorizer.violations("select r.id as rowId from Fq9Row r", Map.of()))
                    .anyMatch(error -> error.contains("RLS_SECTION_PARENT_JOIN_REQUIRED"));
            when(permissions.isEntityReadPermitted("reader", Owner.class)).thenReturn(false);
            assertThat(authorizer.violations(joined, Map.of()))
                    .anyMatch(error -> error.contains("ENTITY-read") && error.contains(Owner.class.getName()));
        }
    }
}
