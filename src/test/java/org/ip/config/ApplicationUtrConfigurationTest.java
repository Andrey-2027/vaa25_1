package org.ip.config;

import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.VaadinServiceInitListener;
import org.ip.views.utr.UtrView;
import org.ip.views.utr.UtrWorkspace;
import org.ipro.crud.EntityLookup;
import org.ipro.query.*;
import org.ipro.query.ui.editor.*;
import org.ipro.query.ui.grid.*;
import org.ipro.query.ui.selection.EntitySelection;
import org.ipro.report.ui.utr.UtrCatalogGateway;
import org.ipro.rls.RlsCurrentUser;
import org.ipro.utr.UtrFileStore;
import org.ipro.utr.ui.UtrUiEnvironment;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

class ApplicationUtrConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ApplicationUtrConfiguration.class);

    @Test void reportRoutePreservesTheExistingWorkspaceRouteWithoutACurrentService() {
        var context = new com.vaadin.flow.server.VaadinServletContext(new org.springframework.mock.web.MockServletContext());
        var service = mock(com.vaadin.flow.server.VaadinService.class);
        when(service.getContext()).thenReturn(context);
        var routes = com.vaadin.flow.router.RouteConfiguration.forRegistry(
                com.vaadin.flow.server.startup.ApplicationRouteRegistry.getInstance(context));
        routes.setRoute("", org.ip.views.MainLayout.class);

        new ApplicationUtrConfiguration().utrRouteRegistration()
                .serviceInit(new com.vaadin.flow.server.ServiceInitEvent(service));

        assertThat(routes.getRoute("")).contains(org.ip.views.MainLayout.class);
        assertThat(routes.getRoute("utr")).contains(org.ip.views.MainLayout.class);
    }

    @Test void disabledFeatureRegistersNoUiPortsOrRouteListener() {
        runner.run(context -> assertThat(context).doesNotHaveBean(UtrUiEnvironment.class)
                .doesNotHaveBean(QueryTableReportOpener.class).doesNotHaveBean(UtrCatalogGateway.class)
                .doesNotHaveBean(VaadinServiceInitListener.class));
        assertThat(UtrView.class.getAnnotation(Route.class)).as("route must be conditional").isNull();
    }
    @Test void enabledFeatureSuppliesTheScreenPortsAndRouteListener() {
        var reports = mock(UtrWorkspace.class);
        var login = mock(org.ip.views.query.QueryWorkbenchAccess.class);
        var grants = mock(org.ipro.rls.AccessService.class);
        when(login.allows()).thenReturn(true);
        runner.withInitializer(context -> context.getBeanFactory().registerScope("vaadin-ui",
                new org.springframework.context.support.SimpleThreadScope()))
            .withBean(UtrWorkspace.class, () -> reports).withPropertyValues("app.utr.enabled=true")
            .withBean(UtrFileStore.class, () -> mock(UtrFileStore.class))
            .withBean(org.ip.views.query.QueryWorkbenchAccess.class, () -> login)
            .withBean(org.ipro.navigation.NavigationAdministrationAccess.class, () -> () -> false)
            .withBean(org.ipro.rls.AccessService.class, () -> grants)
            .withBean(org.ipro.rls.RlsDimensionRegistry.class, () -> mock(org.ipro.rls.RlsDimensionRegistry.class))
            .withBean(org.ip.reports.ReportPermissions.class)
            .withBean(org.ipro.utr.UtrExportService.class, () -> mock(org.ipro.utr.UtrExportService.class))
            .withBean(QueryProjectionCompiler.class, () -> mock(QueryProjectionCompiler.class))
            .withBean(QueryGridEnvironment.class, () -> mock(QueryGridEnvironment.class))
            .withBean(QueryReferenceOpener.class, () -> mock(QueryReferenceOpener.class))
            .withBean(RlsCurrentUser.class, () -> () -> "alice")
            .withBean(ReportProjectionReads.class, () -> {
                var reads = mock(ReportProjectionReads.class); when(reads.inMemoryLimit()).thenReturn(30_000); return reads;
            })
            .withBean(QueryEditorAnalysisService.class, () -> mock(QueryEditorAnalysisService.class))
            .withBean(QueryMetadataCatalogService.class, () -> mock(QueryMetadataCatalogService.class))
            .withBean(ReportPreviewService.class, () -> mock(ReportPreviewService.class))
            .withBean(EntityLookup.class, () -> mock(EntityLookup.class))
            .withBean(EntitySelection.class, () -> mock(EntitySelection.class))
            .withBean(ReportQueryAssemblyService.class, () -> mock(ReportQueryAssemblyService.class))
            .withBean(QuerySnapshotService.class, () -> mock(QuerySnapshotService.class))
            .withBean(QueryBuilderMetadataCatalog.class, () -> mock(QueryBuilderMetadataCatalog.class))
            .run(context -> {
                assertThat(context).hasSingleBean(UtrUiEnvironment.class)
                    .hasSingleBean(QueryTableReportOpener.class).hasSingleBean(UtrCatalogGateway.class)
                    .hasSingleBean(VaadinServiceInitListener.class);
                var query = new org.ipro.query.model.QueryDefinition("select 1", null, null, null, java.util.List.of());
                context.getBean(QueryTableReportOpener.class).open(query);
                context.getBean(UtrCatalogGateway.class).create();
                context.getBean(UtrCatalogGateway.class).open(17);
                context.getBean(UtrCatalogGateway.class).edit(17);
                verify(reports).create(query); verify(reports).create(); verify(reports).open(17); verify(reports).edit(17);
                var canManage = context.getBean(UtrUiEnvironment.class).canManage();
                assertThat(canManage.getAsBoolean()).isFalse();
                when(grants.canUpdate(org.ip.reports.ReportRights.UTR, null, "alice")).thenReturn(true);
                assertThat(canManage.getAsBoolean()).isTrue();
            });
    }
}
