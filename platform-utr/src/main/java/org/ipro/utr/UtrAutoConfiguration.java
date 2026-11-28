package org.ipro.utr;

import org.ipro.query.QueryProjectionCompiler;
import org.ipro.query.ReportProjectionReads;
import org.ipro.query.ReportRunQuota;
import org.ipro.query.config.QueryAutoConfiguration;
import org.ipro.rls.RlsCurrentUser;
import org.ipro.report.catalog.ReportDocumentAccess;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;

@AutoConfiguration(after = QueryAutoConfiguration.class)
@ConditionalOnProperty(name = "app.utr.enabled", havingValue = "true")
public class UtrAutoConfiguration {
    @Bean
    UtrExportService utrExportService(QueryProjectionCompiler compiler, ReportProjectionReads reads,
                                      ReportRunQuota quota, @Value("${app.utr.export.max-rows:30000}") int maxRows) {
        return new UtrExportService(compiler, reads, quota, maxRows);
    }

    @Bean
    UtrCatalogContributor utrCatalogContributor(UtrFileStore store) {
        return new UtrCatalogContributor(store);
    }

    @Bean
    UtrFileStore utrFileStore(@Value("${app.utr.file-store-dir:./data/utr}") String directory,
                              RlsCurrentUser users, QueryProjectionCompiler compiler,
                              @Qualifier("utrDocumentAccess") ObjectProvider<ReportDocumentAccess> access) {
        return new UtrFileStore(Path.of(directory), users, compiler, access.getIfAvailable());
    }
}
