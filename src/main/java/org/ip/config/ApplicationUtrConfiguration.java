package org.ip.config;

import com.vaadin.flow.router.RouteConfiguration;
import com.vaadin.flow.server.VaadinServiceInitListener;
import com.vaadin.flow.server.startup.ApplicationRouteRegistry;
import org.ip.views.MainLayout;
import org.ip.reports.ReportPermissions;
import org.ip.views.query.QueryWorkbenchAccess;
import org.ip.views.utr.UtrWorkspace;
import org.ip.views.utr.UtrView;
import org.ipro.crud.EntityLookup;
import org.ipro.query.QueryBuilderMetadataCatalog;
import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.QuerySnapshotService;
import org.ipro.query.ReportPreviewService;
import org.ipro.query.ReportProjectionReads;
import org.ipro.query.ReportQueryAssemblyService;
import org.ipro.query.ui.editor.QueryEditorAnalysisService;
import org.ipro.query.ui.editor.QueryMetadataCatalogService;
import org.ipro.query.ui.editor.QueryTableReportOpener;
import org.ipro.query.ui.editor.ReportQueryEditor;
import org.ipro.query.ui.grid.QueryGridEnvironment;
import org.ipro.query.ui.grid.QueryReferenceOpener;
import org.ipro.query.ui.selection.EntitySelection;
import org.ipro.report.catalog.ReportCatalogItem;
import org.ipro.report.catalog.ReportDocumentAccess;
import org.ipro.report.ui.utr.UtrCatalogGateway;
import org.ipro.rls.RlsCurrentUser;
import org.ipro.utr.UtrFileStore;
import org.ipro.utr.UtrExportService;
import org.ipro.utr.UtrCatalogContributor;
import org.ipro.utr.ui.UtrUiEnvironment;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.utr.enabled", havingValue = "true")
class ApplicationUtrConfiguration {
    @Bean
    ReportDocumentAccess utrDocumentAccess(ReportPermissions permissions) {
        return permissions.utr();
    }

    @Bean
    VaadinServiceInitListener utrRouteRegistration() {
        return event -> RouteConfiguration.forRegistry(
                ApplicationRouteRegistry.getInstance(event.getSource().getContext())).setRoute("utr", MainLayout.class);
    }

    @Bean
    UtrUiEnvironment utrUiEnvironment(UtrFileStore files, QueryProjectionCompiler compiler, QueryGridEnvironment grid,
            QueryReferenceOpener references, RlsCurrentUser user, ReportProjectionReads reads,
            QueryEditorAnalysisService analysis, QueryMetadataCatalogService catalogs, ReportPreviewService previews,
            EntityLookup lookup, EntitySelection selection, ReportQueryAssemblyService assembly,
            QuerySnapshotService snapshots, QueryBuilderMetadataCatalog constructorCatalog, UtrExportService exports,
            QueryWorkbenchAccess login,
            @org.springframework.beans.factory.annotation.Qualifier("utrDocumentAccess") ReportDocumentAccess permissions) {
        return new UtrUiEnvironment(files, compiler, grid, () -> {
            var editor = new ReportQueryEditor(analysis, catalogs, previews, lookup, selection, assembly, snapshots);
            editor.setQueryConstructorCatalog(constructorCatalog);
            return editor;
        }, references, user::requireAuthenticatedUsername, UtrView::reportUrl, reads.inMemoryLimit(), exports,
                () -> login.allows() && permissions.canCreate(user.requireAuthenticatedUsername()));
    }

    @Bean
    QueryTableReportOpener tableReportOpener(ObjectProvider<UtrWorkspace> reports) {
        return query -> reports.getObject().create(query);
    }

    @Bean
    UtrCatalogGateway utrCatalogGateway(ObjectProvider<UtrWorkspace> reports, ObjectProvider<UtrCatalogContributor> catalog) {
        return new UtrCatalogGateway() {
            @Override public List<ReportCatalogItem> list() { return catalog.getObject().findAll(null, false); }
            @Override public boolean canCreate() { return reports.getObject().canCreate(); }
            @Override public boolean canEdit(long id) { return reports.getObject().canEdit(id); }
            @Override public void create() { reports.getObject().create(); }
            @Override public void open(long id) { reports.getObject().open(id); }
            @Override public void edit(long id) { reports.getObject().edit(id); }
        };
    }
}
