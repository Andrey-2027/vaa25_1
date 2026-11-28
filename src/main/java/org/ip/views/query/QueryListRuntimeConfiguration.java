package org.ip.views.query;

import org.ipro.query.list.QueryListDeclaration;
import org.ipro.query.list.QueryListRegistry;
import org.ipro.query.ui.grid.QueryGridEnvironment;
import org.ipro.query.ui.listform.QueryLists;
import org.ipro.query.ui.listform.QueryListViews;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.List;

@Configuration(proxyBeanMethods = false)
class QueryListRuntimeConfiguration {
    @Bean
    QueryLists queryLists(List<QueryListDeclaration> declarations, QueryListRegistry registry,
                         QueryGridEnvironment environment, QueryListViews views, ApplicationQueryActions actions) {
        return new QueryLists(declarations, registry, environment, views, actions, actions::forList);
    }
}
