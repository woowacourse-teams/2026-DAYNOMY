package org.grit.daynomy.deployment;

import org.flywaydb.core.Flyway;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

/** Runs only datasource and Flyway configuration, without application component scanning. */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class DeploymentMigration {
  public static void main(String[] args) {
    try (var context =
        new SpringApplicationBuilder(DeploymentMigration.class)
            .web(WebApplicationType.NONE)
            .run(args)) {
      var flyway = context.getBean(Flyway.class);
      flyway.validate();
      if (flyway.info().pending().length != 0) {
        throw new IllegalStateException("Unapplied migrations remain");
      }
    }
  }
}
