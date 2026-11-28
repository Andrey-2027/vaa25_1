package org.ip.application.access;

import com.vaadin.flow.component.UI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Shared isolated context only; deliberately contains no inherited test scenarios. */
@SpringBootTest(properties = {
    "spring.config.location=classpath:/application.properties",
    "spring.datasource.url=jdbc:h2:mem:permissions_p0;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "app.demo-data.enabled=false", "app.security-baseline.enabled=false",
    "platform.rest.read.enabled=true", "platform.rest.web.enabled=true"
})
@Transactional
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PermissionIntegrationSupport {
    /** Optional acceptance run, strictly confined to a disposable local database. */
    @DynamicPropertySource
    static void acceptanceDatabase(DynamicPropertyRegistry properties) {
        String url = System.getenv("PERMISSIONS_ACCEPTANCE_URL");
        if (url == null || url.isBlank()) return;
        if (!url.matches("jdbc:postgresql://(localhost|127\\.0\\.0\\.1):[0-9]+/permissions_accept_[a-z0-9_]+")) {
            throw new IllegalArgumentException("Acceptance requires a disposable local permissions_accept_ database");
        }
        properties.add("spring.datasource.url", () -> url);
        properties.add("spring.datasource.username", () -> System.getenv("PERMISSIONS_ACCEPTANCE_USER"));
        properties.add("spring.datasource.password", () -> System.getenv("PERMISSIONS_ACCEPTANCE_PASSWORD"));
        properties.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        properties.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        properties.add("spring.jpa.defer-datasource-initialization", () -> "true");
        properties.add("spring.sql.init.mode", () -> "always");
        properties.add("spring.sql.init.schema-locations", () -> "classpath:permissions-acceptance-postgresql.sql");
    }

    private UI previousUi;
    @BeforeEach void bindUi() { previousUi = UI.getCurrent(); UI.setCurrent(new UI()); }
    @AfterEach void unbindUi() { UI.setCurrent(previousUi); }
}
