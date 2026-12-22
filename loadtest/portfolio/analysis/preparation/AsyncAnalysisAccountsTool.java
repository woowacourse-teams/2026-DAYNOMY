package org.grit.daynomy.loadtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.grit.daynomy.auth.token.JwtTokenProvider;
import org.grit.daynomy.member.domain.MemberRole;

/** Manual, insert-only dev fixture preparation. Never starts application schedulers. */
public final class AsyncAnalysisAccountsTool {
  private static final ObjectMapper JSON = new ObjectMapper();

  public static void main(String[] args) {
    if (args.length == 0 || List.of(args).contains("--help")) {
      System.out.println(
          "Run only against dev with LOADTEST_ENVIRONMENT=dev. "
              + "Select 1-5 listed KOSPI/KOSDAQ asset IDs with prices from the last 7 days.");
      System.out.println(
          "--env-file PATH --namespace lta-YYYYMMDD-NN --asset-ids ID,ID "
              + "--confirm-dev-insert yes [--users 5] [--token-seconds 3600]");
      System.out.println(
          "Creates users + one warmup + one recovery; no subscriptions or analysis. "
              + "Output: loadtest/.local/<namespace>-accounts.json (0600). "
              + "Pending files are not proof of committed accounts. Never upload them.");
      return;
    }
    try {
      execute(args);
    } catch (Exception failure) {
      // JDBC and filesystem errors may include credentials, SQL values or tokens.
      System.err.println(
          "Preparation failed; details suppressed to protect private settings. "
              + "Existing data/files were not overwritten. Inspect the new cohort before retrying; "
              + "a .pending file is not usable and commit status may be uncertain after a connection loss.");
      System.exit(1);
    }
  }

  static void execute(String[] args) throws Exception {
    Map<String, String> options = new HashMap<>();
    var allowed =
        List.of(
            "--env-file",
            "--namespace",
            "--asset-ids",
            "--confirm-dev-insert",
            "--users",
            "--token-seconds");
    require(args.length % 2 == 0);
    for (int i = 0; i < args.length; i += 2) {
      require(allowed.contains(args[i]) && options.putIfAbsent(args[i], args[i + 1]) == null);
    }
    String namespace = options.getOrDefault("--namespace", "");
    int users = Integer.parseInt(options.getOrDefault("--users", "5"));
    long seconds = Long.parseLong(options.getOrDefault("--token-seconds", "3600"));
    List<Long> assets =
        List.of(options.getOrDefault("--asset-ids", "").split(",")).stream()
            .map(Long::parseLong)
            .toList();
    validate(namespace, users, seconds, assets);
    require("yes".equals(options.get("--confirm-dev-insert")));
    require("dev".equals(System.getenv("LOADTEST_ENVIRONMENT")));
    require(options.containsKey("--env-file"));

    // Read private settings only when the operator explicitly runs this command.
    var env = PortfolioLoadtestTool.readEnvironment(options.get("--env-file"));
    String url = env.getOrDefault("DB_URL", "");
    require(url.startsWith("jdbc:postgresql://"));
    URI uri = URI.create(url.substring(5));
    require(uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null);
    var issuer =
        new JwtTokenProvider("daynomy", env.get("JWT_SECRET"), seconds * 1000, seconds * 1000);
    Path output = PortfolioLoadtestTool.localFile(namespace + "-accounts.json");
    Path pending = output.resolveSibling(output.getFileName() + ".pending");
    require(!Files.exists(output) && !Files.exists(pending));
    Files.createDirectories(output.getParent());
    Properties properties = new Properties();
    properties.setProperty("user", env.get("DB_USERNAME"));
    properties.setProperty("password", env.get("DB_PASSWORD"));
    properties.setProperty("connectTimeout", "5");
    properties.setProperty("ApplicationName", "async-analysis-account-preparation");
    try (Connection c = DriverManager.getConnection(url, properties)) {
      c.setAutoCommit(false);
      try {
        ArrayNode accounts = create(c, namespace, users, assets, issuer);
        Files.createFile(
            pending,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(
            pending,
            JSON.writerWithDefaultPrettyPrinter().writeValueAsString(accounts),
            StandardOpenOption.WRITE);
        c.commit();
      } catch (Exception failure) {
        c.rollback();
        throw failure;
      }
    }
    // No replacement: a publication failure retains the private pending file for operator recovery.
    Files.move(pending, output);
    System.out.println(
        "Created "
            + users
            + " measurement accounts + 1 warmup + 1 recovery. "
            + "Token lifetime: "
            + seconds
            + " seconds. Private JSON: "
            + output);
    System.out.println(
        "No email subscription, saved analysis, shared Secret or server setting changed. "
            + "All accounts share the selected stocks; this does not guarantee a cold cache.");
  }

  static void validate(String namespace, int users, long seconds, List<Long> assets) {
    require(namespace.matches("lta-[0-9]{8}-[0-9]{2}"));
    require(users >= 1 && users <= 100 && seconds >= 60 && seconds <= 86400);
    require(
        !assets.isEmpty()
            && assets.size() <= 5
            && assets.stream().allMatch(id -> id > 0)
            && assets.stream().distinct().count() == assets.size());
  }

  static ArrayNode create(
      Connection c, String namespace, int users, List<Long> assets, JwtTokenProvider issuer)
      throws Exception {
    validate(namespace, users, 3600, assets);
    require(!c.getAutoCommit());
    try (var s = c.createStatement()) {
      s.execute("SET LOCAL lock_timeout = '5s'");
      s.execute("SET LOCAL statement_timeout = '30s'");
      s.execute("SET LOCAL TIME ZONE 'Asia/Seoul'");
    }
    try (var s = c.prepareStatement("SELECT pg_try_advisory_xact_lock(1027, 1)")) {
      try (var r = s.executeQuery()) {
        r.next();
        require(r.getBoolean(1));
      }
    }
    try (var s =
        c.prepareStatement(
            "SELECT count(*) FROM members WHERE provider_id LIKE ? OR nickname LIKE ?")) {
      s.setString(1, namespace + "-%");
      s.setString(2, namespace + "-%");
      try (var r = s.executeQuery()) {
        r.next();
        require(r.getInt(1) == 0);
      }
    }
    List<Stock> stocks = new ArrayList<>();
    for (Long id : assets) {
      try (var s =
          c.prepareStatement(
              """
          SELECT a.name, p.close_price FROM assets a JOIN LATERAL (
            SELECT close_price FROM stock_daily_prices WHERE asset_id = a.id
            AND base_date <= CURRENT_DATE AND base_date >= CURRENT_DATE - 7
            ORDER BY base_date DESC LIMIT 1
          ) p ON true WHERE a.id = ? AND a.category = 'STOCK'
            AND a.market IN ('KOSPI','KOSDAQ') AND a.listed = true AND p.close_price > 0
          """)) {
        s.setLong(1, id);
        try (var r = s.executeQuery()) {
          require(r.next());
          stocks.add(new Stock(id, r.getString(1), r.getBigDecimal(2)));
        }
      }
    }
    require(stocks.stream().map(Stock::name).distinct().count() == stocks.size());
    ArrayNode accounts = JSON.createArrayNode();
    for (int number = 1; number <= users + 2; number++) {
      String name = namespace + "-" + number;
      long member;
      try (var s =
          c.prepareStatement(
              """
          INSERT INTO members(provider,provider_id,email,nickname,role,status,created_at,updated_at)
          VALUES ('GOOGLE',?,?,?,'USER','ACTIVE',now(),now()) RETURNING id
          """)) {
        s.setString(1, name);
        s.setString(2, name + "@example.invalid");
        s.setString(3, name);
        try (var r = s.executeQuery()) {
          r.next();
          member = r.getLong(1);
        }
      }
      long portfolio;
      try (var s =
          c.prepareStatement(
              "INSERT INTO portfolios(member_id,created_at,updated_at) VALUES (?,now(),now()) RETURNING id")) {
        s.setLong(1, member);
        try (var r = s.executeQuery()) {
          r.next();
          portfolio = r.getLong(1);
        }
      }
      for (Stock stock : stocks) {
        try (var s =
            c.prepareStatement(
                """
            INSERT INTO portfolio_holdings(portfolio_id,asset_id,quantity,average_purchase_price,created_at,updated_at)
            VALUES (?,?,10,?,now(),now())
            """)) {
          s.setLong(1, portfolio);
          s.setLong(2, stock.id());
          s.setBigDecimal(3, stock.price());
          s.executeUpdate();
        }
        try (var s =
            c.prepareStatement(
                """
            INSERT INTO portfolio_holding_histories(portfolio_id,asset_id,change_type,quantity,
              average_purchase_price,effective_date,fee,tax,created_at,updated_at)
            VALUES (?,?,'OPENING_BALANCE',10,?,CURRENT_DATE,0,0,now(),now())
            """)) {
          s.setLong(1, portfolio);
          s.setLong(2, stock.id());
          s.setBigDecimal(3, stock.price());
          s.executeUpdate();
        }
      }
      var account =
          accounts
              .addObject()
              .put("memberId", member)
              .put("accessToken", issuer.createTokenPair(member, MemberRole.USER).accessToken());
      var names = account.putArray("assetNames");
      stocks.forEach(stock -> names.add(stock.name()));
      if (number == users + 1) account.put("warmup", true);
      if (number == users + 2) account.put("recovery", true);
    }
    return accounts;
  }

  private static void require(boolean condition) {
    if (!condition) throw new IllegalArgumentException("Invalid preparation precondition");
  }

  private record Stock(long id, String name, java.math.BigDecimal price) {}
}
