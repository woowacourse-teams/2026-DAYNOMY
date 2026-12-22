package org.grit.daynomy.loadtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Base64;
import java.util.List;
import org.grit.daynomy.auth.token.JwtTokenProvider;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class AsyncAnalysisAccountsToolTest {
  @Container
  static final PostgreSQLContainer DATABASE = new PostgreSQLContainer("postgres:17-alpine");

  @Test
  void preservesExistingRowsIssuesCompatibleTokensAndRejectsDuplicateCohorts() throws Exception {
    try (Connection c =
            DriverManager.getConnection(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        var s = c.createStatement()) {
      for (String migration :
          List.of(
              "V1__init_schema.sql",
              "V11__add_stock_master_columns.sql",
              "V12__create_stock_daily_prices.sql",
              "V15__create_portfolio_tracking.sql",
              "V30__separate_private_google_name.sql",
              "V33__add_portfolio_transaction_ledger.sql",
              "V51__preserve_us_stock_price_precision.sql",
              "V53__support_usd_portfolio_transactions.sql")) {
        s.execute(Files.readString(Path.of("src/main/resources/db/migration", migration)));
      }
      s.execute(
          """
          INSERT INTO members(provider,provider_id,email,nickname,role,status,created_at,updated_at)
          VALUES('GOOGLE','existing','existing@example.invalid','existing','USER','ACTIVE',now(),now());
          INSERT INTO portfolios(member_id,created_at,updated_at) SELECT id,now(),now() FROM members;
          INSERT INTO assets(name,category,asset_code,market,listed,created_at,updated_at)
          VALUES('Test stock','STOCK','TEST','KOSPI',true,now(),now());
          INSERT INTO stock_daily_prices(asset_id,base_date,close_price,created_at,updated_at)
          VALUES(1,CURRENT_DATE,10000,now(),now());
          INSERT INTO portfolio_holdings(portfolio_id,asset_id,quantity,average_purchase_price,created_at,updated_at)
          VALUES(1,1,23,9000,now(),now());
          """);
      String before = snapshot(c);
      var issuer =
          new JwtTokenProvider(
              "daynomy", Base64.getEncoder().encodeToString(new byte[32]), 3600000, 3600000);
      c.setAutoCommit(false);
      var accounts = AsyncAnalysisAccountsTool.create(c, "lta-20261222-01", 5, List.of(1L), issuer);
      c.commit();
      assertThat(snapshot(c)).isEqualTo(before);
      assertThat(accounts).hasSize(7);
      assertThat(accounts.get(5).path("warmup").asBoolean()).isTrue();
      assertThat(accounts.get(6).path("recovery").asBoolean()).isTrue();
      for (var account : accounts) {
        var token = issuer.parseAccessToken(account.path("accessToken").asText());
        assertThat(token.getSubject()).isEqualTo(account.path("memberId").asText());
        assertThat(token.getClaimAsString("role")).isEqualTo("USER");
        assertThat(account.path("assetNames").get(0).asText()).isEqualTo("Test stock");
      }
      assertThatThrownBy(
              () -> AsyncAnalysisAccountsTool.create(c, "lta-20261222-01", 5, List.of(1L), issuer))
          .isInstanceOf(IllegalArgumentException.class);
      c.rollback();
      // Simulate an insert failure after a new member and portfolio have been inserted.
      s.execute(
          """
          CREATE FUNCTION reject_fixture_holding() RETURNS trigger LANGUAGE plpgsql AS $$
          BEGIN RAISE EXCEPTION 'simulated insert failure'; END $$;
          CREATE TRIGGER reject_fixture_holding BEFORE INSERT ON portfolio_holdings
          FOR EACH ROW EXECUTE FUNCTION reject_fixture_holding();
          """);
      c.commit();
      assertThatThrownBy(
              () -> AsyncAnalysisAccountsTool.create(c, "lta-20261222-02", 5, List.of(1L), issuer))
          .isInstanceOf(java.sql.SQLException.class);
      c.rollback();
      try (var r =
          s.executeQuery(
              "SELECT count(*) FROM members WHERE provider_id LIKE 'lta-20261222-02-%'")) {
        r.next();
        assertThat(r.getInt(1)).isZero();
      }
      assertThat(snapshot(c)).isEqualTo(before);
      try (var r = s.executeQuery("SELECT count(*) FROM members")) {
        r.next();
        assertThat(r.getInt(1)).isEqualTo(8);
      }
    }
  }

  @Test
  void rejectsUnsafeNamespaceSizeLifetimeAndAssetSelection() {
    assertThatThrownBy(() -> AsyncAnalysisAccountsTool.validate("existing", 5, 3600, List.of(1L)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> AsyncAnalysisAccountsTool.validate("lta-20261222-01", 101, 3600, List.of(1L)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> AsyncAnalysisAccountsTool.validate("lta-20261222-01", 5, 86401, List.of(1L)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> AsyncAnalysisAccountsTool.validate("lta-20261222-01", 5, 3600, List.of(1L, 1L)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private String snapshot(Connection c) throws Exception {
    StringBuilder result = new StringBuilder();
    for (String table :
        List.of("members", "portfolios", "portfolio_holdings", "assets", "stock_daily_prices")) {
      try (var s = c.createStatement();
          var r = s.executeQuery("SELECT row_to_json(t)::text FROM " + table + " t WHERE id = 1")) {
        while (r.next()) result.append(r.getString(1));
      }
    }
    return result.toString();
  }
}
