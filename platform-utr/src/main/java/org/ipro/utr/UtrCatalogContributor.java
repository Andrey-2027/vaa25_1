package org.ipro.utr;

import org.ipro.report.catalog.ReportCatalogContributor;
import org.ipro.report.catalog.ReportCatalogItem;
import org.ipro.report.catalog.ReportCatalogItemFactory;
import org.ipro.report.catalog.ReportEngineType;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;

/** Visibility is enforced by the same file store for the catalog and direct URLs. */
public final class UtrCatalogContributor implements ReportCatalogContributor {
    private final UtrFileStore files;
    public UtrCatalogContributor(UtrFileStore files) { this.files = files; }
    @Override public ReportEngineType type() { return ReportEngineType.UTR; }
    @Override public List<ReportCatalogItem> findAll(String term, boolean includeDisabled) {
        try { return files.list(term).stream().map(UtrCatalogContributor::item).toList(); }
        catch (AccessDeniedException denied) { return List.of(); }
    }
    @Override public ReportCatalogItem find(Long id) { return item(files.find(id)); }
    private static ReportCatalogItem item(UtrFileStore.Entry entry) {
        return ReportCatalogItemFactory.of(entry.id(), ReportEngineType.UTR, entry.title(), entry.description(), true, false);
    }
}
