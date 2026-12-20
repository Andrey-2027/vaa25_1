package org.ip.lg00;

import org.ip.Application;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** Separate classpath, fixed loopback binding and disposable database. No external application.properties. */
public final class LayoutLab {
    static final String DATABASE = "jdbc:h2:mem:ef15_layout_lab;DB_CLOSE_DELAY=-1";

    public static void main(String[] args) {
        if (args.length != 0) throw new IllegalArgumentException("The layout lab takes no launch arguments");
        new SpringApplicationBuilder(Application.class)
            .run("--spring.config.location=classpath:/layout-lab.properties",
                 "--spring.profiles.active=test,layout-lab",
                 "--server.address=127.0.0.1", "--server.port=18185",
                 "--spring.datasource.url=" + DATABASE,
                 "--spring.datasource.hikari.jdbc-url=" + DATABASE,
                 "--spring.datasource.driver-class-name=org.h2.Driver",
                 "--spring.datasource.username=sa", "--spring.datasource.password=",
                 "--spring.h2.console.enabled=false", "--vaadin.launch-browser=false");
    }
}
