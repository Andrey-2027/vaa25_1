package org.ip.probe.permissionsz0;

import com.vaadin.flow.router.RouteConfiguration;
import com.vaadin.flow.server.VaadinServiceInitListener;
import com.vaadin.flow.server.startup.ApplicationRouteRegistry;
import com.vaadin.flow.spring.annotation.EnableVaadin;
import java.util.Map;
import org.ip.application.access.PermissionTreeGridPrototype;
import org.ip.application.access.PermissionWorkspaceZ1Preview;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/** Standalone loopback fixture, outside normal source scanning. No application DB or services. */
@Configuration(proxyBeanMethods = false)
@org.springframework.context.annotation.Profile("permissions-z0-prototype")
@EnableAutoConfiguration
@EnableVaadin("org.ip.application.access")
public class PermissionsZ0Application {
    public static void main(String[] args) {
        var excluded = ImportCandidates.load(AutoConfiguration.class, PermissionsZ0Application.class.getClassLoader())
            .getCandidates().stream().filter(name -> name.startsWith("org.ipro.") || name.contains("DataSource")
                || name.contains("HibernateJpa") || name.contains("JpaRepositories")
                || name.contains("UserDetailsServiceAutoConfiguration")).toList();
        var app = new SpringApplication(PermissionsZ0Application.class);
        app.setAdditionalProfiles("permissions-z0-prototype");
        app.setDefaultProperties(Map.of("server.address", "127.0.0.1", "server.port", "8087",
            "spring.config.location", "optional:file:outputs/permissions-z/empty.properties",
            "spring.autoconfigure.exclude", String.join(",", excluded),
            "vaadin.allowed-packages", "org.ip.application.access",
            "vaadin.launch-browser", "false", "vaadin.node-auto-update", "false"));
        app.run(args);
    }
    @Bean VaadinServiceInitListener prototypeRoute() {
        return event -> {
            var routes = RouteConfiguration.forRegistry(ApplicationRouteRegistry.getInstance(event.getSource().getContext()));
            routes.setRoute("permissions-z0", PermissionTreeGridPrototype.class);
            routes.setRoute("permissions-z1", PermissionWorkspaceZ1Preview.class);
        };
    }
    @Bean SecurityFilterChain fixtureSecurity(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).csrf(csrf -> csrf.disable()).build();
    }
}
