package org.ip.reports;

import org.ipro.navigation.NavigationAdministrationAccess;
import org.ipro.report.catalog.ReportDocumentAccess;
import org.ipro.rls.AccessService;
import org.ipro.rls.RlsDimensionKind;
import org.ipro.rls.RlsDimensionRegistry;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.function.BiPredicate;

@Component
public class ReportPermissions implements InitializingBean {
    private final AccessService grants;
    private final NavigationAdministrationAccess administration;
    private final RlsDimensionRegistry dimensions;

    public ReportPermissions(AccessService grants, NavigationAdministrationAccess administration,
                             RlsDimensionRegistry dimensions) {
        this.grants = grants;
        this.administration = administration;
        this.dimensions = dimensions;
    }

    @Override public void afterPropertiesSet() {
        // The report id addresses a file. The checks use grants directly and never activate a Hibernate filter.
        dimensions.registerDynamicDimension(ReportRights.UTR_DOCUMENT, RlsDimensionKind.CHECK_ONLY);
        dimensions.registerDynamicDimension(ReportRights.UNIDR_DOCUMENT, RlsDimensionKind.CHECK_ONLY);
    }

    public ReportDocumentAccess utr() {
        return policy(ReportRights.UTR, ReportRights.UTR_DOCUMENT, true);
    }

    public ReportDocumentAccess uniDr() {
        return policy(ReportRights.UNIDR, ReportRights.UNIDR_DOCUMENT, false);
    }

    private ReportDocumentAccess policy(String createKey, String documentKey, boolean requireManagementForAuthor) {
        return new ReportDocumentAccess() {
            @Override public boolean canCreate(String user) {
                return administration.isAdministrator() || grants.canUpdate(createKey, null, user);
            }

            @Override public BiPredicate<Long, String> runnableReports(String user) {
                if (administration.isAdministrator()) return (id, author) -> true;
                var ids = grants.getReadableIds(documentKey, user);
                if (ids == null) return (id, author) -> true;
                var allowed = new HashSet<>(ids);
                return (id, author) -> user.equals(author) || allowed.contains(id);
            }

            @Override public boolean canEdit(long id, String author, String user) {
                return administration.isAdministrator()
                        || user.equals(author) && (!requireManagementForAuthor || canCreate(user))
                        || grants.canUpdate(documentKey, id, user);
            }
        };
    }
}
