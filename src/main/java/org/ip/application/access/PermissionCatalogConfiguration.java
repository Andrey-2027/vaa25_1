package org.ip.application.access;

import java.util.List;
import java.util.Set;
import org.ip.web.ReportJpqlPreviewController;
import org.ipro.rls.c5.C5Operation;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class PermissionCatalogConfiguration {
    /** Explicit system-wide groups; a missing subsystem alone never implies common rights. */
    public static final Set<String> COMMON_GROUPS = Set.of("aux:administration", "aux:system", "aux:actions", "aux:reports");
    @Bean
    public LegacyPermissionDefinition utrCreationPermissionMetadata() {
        return reportCreation(org.ip.reports.ReportRights.UTR, "Создание отчётов UTR");
    }

    @Bean
    public LegacyPermissionDefinition uniDrCreationPermissionMetadata() {
        return reportCreation(org.ip.reports.ReportRights.UNIDR, "Создание отчётов UniDR");
    }

    private static LegacyPermissionDefinition reportCreation(String key, String title) {
        var binding = new PermissionBinding(key, PermissionBinding.Authority.RLS,
                PermissionBinding.Flag.UPDATE, Set.of(C5Operation.UPDATE));
        return new LegacyPermissionDefinition(key, title, "aux:reports", "Отчёты",
                List.of(new PermissionObjectRow.Column("Создание", binding)));
    }

    @Bean
    public LegacyPermissionDefinition jpqlPreviewPermissionMetadata() {
        String key = ReportJpqlPreviewController.JPQL_PREVIEW_DIMENSION;
        var binding = new PermissionBinding(key, PermissionBinding.Authority.RLS,
            PermissionBinding.Flag.READ, Set.of(C5Operation.READ));
        return new LegacyPermissionDefinition(key, "Предпросмотр JPQL", "aux:reports", "Отчёты",
            List.of(new PermissionObjectRow.Column("Доступ", binding)));
    }
}
