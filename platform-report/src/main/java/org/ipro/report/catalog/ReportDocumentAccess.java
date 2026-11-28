package org.ipro.report.catalog;

import java.util.function.BiPredicate;

/** Access to saved report definitions. Data access is checked by the execution engine. */
public interface ReportDocumentAccess {
    boolean canCreate(String user);

    BiPredicate<Long, String> runnableReports(String user);

    boolean canEdit(long id, String author, String user);
}
