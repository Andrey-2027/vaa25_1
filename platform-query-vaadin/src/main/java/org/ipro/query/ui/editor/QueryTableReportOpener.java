package org.ipro.query.ui.editor;

import org.ipro.query.model.QueryDefinition;

/** Optional application handoff from the query workbench to a new table report. */
@FunctionalInterface
public interface QueryTableReportOpener {
    void open(QueryDefinition query);
}
