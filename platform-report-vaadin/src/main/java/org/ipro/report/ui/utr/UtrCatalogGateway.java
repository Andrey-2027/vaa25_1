package org.ipro.report.ui.utr;

import org.ipro.report.catalog.ReportCatalogItem;

import java.util.List;

/** Optional UTR actions. The catalog does not depend on the UTR screen or its file store. */
public interface UtrCatalogGateway {
    List<ReportCatalogItem> list();
    boolean canCreate();
    boolean canEdit(long id);
    void create();
    void open(long id);
    void edit(long id);
}
