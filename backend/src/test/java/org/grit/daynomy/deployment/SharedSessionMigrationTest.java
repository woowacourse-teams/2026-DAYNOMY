package org.grit.daynomy.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SharedSessionMigrationTest extends SharedDatabaseTest {
  @Test
  void standaloneMigrationPreservesOldDatabaseAndCanBeRetried(@TempDir Path oldSql)
      throws Exception {
    String schema = "compatible_upgrade_" + UUID.randomUUID().toString().replace("-", "");
    try (var paths = Files.list(Path.of("src/main/resources/db/migration"))) {
      for (var file : paths.toList()) {
        var name = file.getFileName().toString();
        if (name.matches("V[0-9]+__.*\\.sql(\\.conf)?")
            && Integer.parseInt(name.substring(1, name.indexOf("__"))) <= 99) {
          Files.copy(file, oldSql.resolve(file.getFileName()));
        }
      }
    }
    var old =
        Flyway.configure()
            .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
            .dataSource(POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword())
            .schemas(schema)
            .defaultSchema(schema)
            .locations("filesystem:" + oldSql)
            .load();
    String[] args = {
      "--spring.datasource.url=" + POSTGRESQL.getJdbcUrl(),
      "--spring.datasource.username=" + POSTGRESQL.getUsername(),
      "--spring.datasource.password=" + POSTGRESQL.getPassword(),
      "--spring.flyway.schemas=" + schema,
      "--spring.flyway.default-schema=" + schema,
      "--spring.config.import=",
      "--spring.datasource.driver-class-name=org.postgresql.Driver",
      "--spring.profiles.active=test"
    };
    try (var connection =
            DriverManager.getConnection(
                POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
        var sql = connection.createStatement()) {
      old.migrate();
      connection.setSchema(schema);
      sql.executeUpdate(
          "INSERT INTO assets(name, category, asset_code, created_at, updated_at) VALUES ('Compatibility fixture', 'STOCK', 'COMPAT', now(), now())");
      var history = new java.util.TreeMap<String, Integer>();
      try (var rows =
          sql.executeQuery(
              "SELECT version, checksum FROM flyway_schema_history WHERE version IS NOT NULL")) {
        while (rows.next()) history.put(rows.getString(1), rows.getInt(2));
      }
      DeploymentMigration.main(args);
      DeploymentMigration.main(args);
      old.validate();
      assertThat(old.migrate().migrationsExecuted).isZero();
      try (var rows =
          sql.executeQuery(
              "SELECT version, checksum FROM flyway_schema_history WHERE version::integer <= 99")) {
        var after = new java.util.TreeMap<String, Integer>();
        while (rows.next()) after.put(rows.getString(1), rows.getInt(2));
        assertThat(after).isEqualTo(history);
      }
      assertThat(
              sql.executeUpdate(
                  "UPDATE assets SET name='Still writable' WHERE asset_code='COMPAT'"))
          .isEqualTo(1);
      try (var rows = sql.executeQuery("SELECT name FROM assets WHERE asset_code='COMPAT'")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo("Still writable");
      }
      try (var rows = sql.executeQuery("SELECT count(*) FROM portfolio_news_events")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getLong(1)).isZero();
      }
      sql.executeUpdate("UPDATE flyway_schema_history SET checksum=0 WHERE version='100'");
      assertThatThrownBy(() -> DeploymentMigration.main(args)).isInstanceOf(Exception.class);
    } finally {
      try (var connection =
              DriverManager.getConnection(
                  POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
          var sql = connection.createStatement()) {
        sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      }
    }
  }

  @Test
  void upgradesProductionV90WithExpectedAdditionalTablesAndPreservesHistory() throws Exception {
    String schema = "production_upgrade_" + UUID.randomUUID().toString().replace("-", "");
    var configuration =
        Flyway.configure()
            .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
            .dataSource(POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword())
            .schemas(schema)
            .defaultSchema(schema);
    try (var connection =
            DriverManager.getConnection(
                POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
        var sql = connection.createStatement()) {
      configuration.target("90").load().migrate();
      connection.setSchema(schema);
      var existingTables = new java.util.TreeMap<String, Long>();
      try (var rows =
          sql.executeQuery(
              "SELECT relname, oid FROM pg_class WHERE relnamespace = '"
                  + schema
                  + "'::regnamespace AND relkind='r'")) {
        while (rows.next()) existingTables.put(rows.getString(1), rows.getLong(2));
      }
      var oldHistory = new java.util.TreeMap<String, Integer>();
      try (var rows =
          sql.executeQuery(
              "SELECT version, checksum FROM flyway_schema_history WHERE version IS NOT NULL")) {
        while (rows.next()) oldHistory.put(rows.getString(1), rows.getInt(2));
      }
      configuration.target("latest").load().migrate();
      configuration.load().validate();
      assertThat(configuration.load().migrate().migrationsExecuted).isZero();
      var newTables = new java.util.TreeMap<String, Long>();
      try (var rows =
          sql.executeQuery(
              "SELECT relname, oid FROM pg_class WHERE relnamespace = '"
                  + schema
                  + "'::regnamespace AND relkind='r'")) {
        while (rows.next()) newTables.put(rows.getString(1), rows.getLong(2));
      }
      assertThat(newTables).containsAllEntriesOf(existingTables);
      newTables.keySet().removeAll(existingTables.keySet());
      assertThat(newTables.keySet())
          .containsExactlyInAnyOrder(
              "portfolio_analysis_shares",
              "portfolio_analysis_comments",
              "portfolio_review_proposals",
              "portfolio_transaction_requests",
              "spring_session",
              "spring_session_attributes",
              "guest_portfolio_analysis_trials",
              "portfolio_news_collection_runs",
              "portfolio_news_sources",
              "portfolio_news_event_extractions",
              "portfolio_news_events",
              "portfolio_news_event_evidence",
              "portfolio_asset_aliases",
              "portfolio_event_asset_matches",
              "portfolio_news_event_companies");
      try (var rows =
          sql.executeQuery(
              "SELECT version, checksum FROM flyway_schema_history WHERE version::integer <= 90")) {
        var history = new java.util.TreeMap<String, Integer>();
        while (rows.next()) history.put(rows.getString(1), rows.getInt(2));
        assertThat(history).isEqualTo(oldHistory);
      }
    } finally {
      try (var connection =
              DriverManager.getConnection(
                  POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
          var sql = connection.createStatement()) {
        sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      }
    }
  }

  @Test
  void upgradesExistingTradeMigrationWithoutChangingItsHistoryOrTable() throws Exception {
    String schema = "session_upgrade_" + UUID.randomUUID().toString().replace("-", "");
    var configuration =
        Flyway.configure()
            .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
            .dataSource(POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword())
            .schemas(schema)
            .defaultSchema(schema);
    try (var connection =
            DriverManager.getConnection(
                POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
        var sql = connection.createStatement()) {
      configuration.target("98").load().migrate();
      connection.setSchema(schema);
      long tradeTable;
      try (var row = sql.executeQuery("SELECT 'portfolio_transaction_requests'::regclass::oid")) {
        assertThat(row.next()).isTrue();
        tradeTable = row.getLong(1);
      }
      configuration.target("latest").load().migrate();
      configuration.load().validate();
      try (var row =
          sql.executeQuery(
              "SELECT script, checksum FROM flyway_schema_history WHERE version = '98'")) {
        assertThat(row.next()).isTrue();
        assertThat(row.getString(1)).isEqualTo("V98__create_portfolio_transaction_requests.sql");
        assertThat(row.getInt(2)).isEqualTo(-569021117);
      }
      try (var row = sql.executeQuery("SELECT 'portfolio_transaction_requests'::regclass::oid")) {
        assertThat(row.next()).isTrue();
        assertThat(row.getLong(1)).isEqualTo(tradeTable);
      }
      try (var row =
          sql.executeQuery(
              "SELECT count(*) FROM information_schema.tables WHERE table_schema = '"
                  + schema
                  + "' AND table_name IN ('spring_session', 'spring_session_attributes', 'guest_portfolio_analysis_trials')")) {
        assertThat(row.next()).isTrue();
        assertThat(row.getInt(1)).isEqualTo(3);
      }
    } finally {
      try (var connection =
              DriverManager.getConnection(
                  POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
          var sql = connection.createStatement()) {
        sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      }
    }
  }
}
