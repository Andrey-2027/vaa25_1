package org.ipro.query.ui.admin;

import org.ipro.query.ui.parameters.QueryParametersEditor;
import org.ipro.query.ui.selection.EntitySelection;

import java.util.function.Function;

/** The administrator and UTR use the same parameter definition editor. */
final class QueryListParametersTab extends QueryParametersEditor {
    QueryListParametersTab(EntitySelection selection, Function<String, String> entityTitle, Runnable changed) {
        super(selection, entityTitle, changed);
    }
}
