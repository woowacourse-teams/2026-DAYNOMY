package org.grit.daynomy.portfolio.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.grit.daynomy.asset.domain.Asset;
import org.grit.daynomy.asset.domain.StockMarket;
import org.grit.daynomy.member.domain.Member;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@ActiveProfiles("test")
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PortfolioNewsCollectionRepository.class)
class PortfolioNewsCollectionRepositoryTest extends SharedDatabaseTest {
  private static final Instant NOW = Instant.parse("2026-11-25T14:59:00Z");
  @Autowired private PortfolioNewsCollectionRepository repository;
  @Autowired private JdbcClient jdbc;
  @Autowired private TestEntityManager entityManager;

  @Test
  void singleDailySlotEventuallyCollectsHeldAssetsInsteadOfRepeatingMacro() {
    var asset =
        entityManager.persist(
            Asset.listedStock(
                "Acme", "ACME", StockMarket.NASDAQ, null, LocalDate.of(2026, 11, 25)));
    hold(asset);
    entityManager.flush();
    var seen = new java.util.ArrayList<String>();
    for (int day = 0; day < 3; day++) {
      var at = NOW.plusSeconds(day * 86400L);
      var target = repository.targets(1).getFirst();
      seen.add(target.key());
      var run = repository.claim(target.key(), at, 1).orElseThrow();
      assertThat(repository.complete(run, PortfolioNewsCollection.failed("SEARCH_FAILED"), at))
          .isTrue();
    }
    assertThat(seen).containsExactly("macro:KR", "macro:US", "asset:" + asset.getId());
  }

  @Test
  void evidenceRecoveryOnlyExcludesRecentSourcesOfTheSameAsset() {
    var run = repository.claim("asset:123", NOW, 18).orElseThrow();
    var source = collected("same-asset");
    repository.complete(run, source, NOW);
    var other = repository.claim("asset:456", NOW, 18).orElseThrow();
    repository.complete(other, collected("other-asset"), NOW);
    assertThat(repository.recentSourceUrls("asset:123", NOW.minusSeconds(1)))
        .containsExactly(source.sources().getFirst().url());
    assertThat(repository.recentSourceUrls("asset:123", NOW.plusSeconds(1))).isEmpty();
  }

  @Test
  void recoveryReservationSharesDailyBudgetAndHasItsOwnCooldown() {
    var initial = repository.claim("asset:123", NOW, 2).orElseThrow();
    repository.complete(initial, PortfolioNewsCollection.failed("SOURCE_UNAVAILABLE"), NOW);
    assertThat(repository.claim("recovery:asset:123", NOW, 1)).isEmpty();
    var recovery = repository.claim("recovery:asset:123", NOW, 2).orElseThrow();
    repository.complete(recovery, PortfolioNewsCollection.failed("RECOVERY_FAILED"), NOW);
    assertThat(repository.claim("asset:456", NOW, 2)).isEmpty();
    assertThat(repository.claim("recovery:asset:123", NOW.plusSeconds(30), 18)).isEmpty();
  }

  @Test
  void evidenceRecoveryAfterCollectionKeepsItsOwnCooldownAndSharedBudget() {
    var initial = repository.claim("asset:123", NOW, 18).orElseThrow();
    repository.complete(initial, collected("unusable-event"), NOW);
    assertThat(repository.claim("asset:123", NOW.plusSeconds(1), 18)).isEmpty();
    assertThat(repository.claim("evidence:asset:123", NOW.plusSeconds(1), 1)).isEmpty();
    var recovery = repository.claim("evidence:asset:123", NOW.plusSeconds(1), 18).orElseThrow();
    assertThat(repository.claim("evidence:asset:456", NOW.plusSeconds(2), 18)).isEmpty();
    repository.complete(
        recovery, PortfolioNewsCollection.failed("NO_USABLE_EVENT"), NOW.plusSeconds(2));
    assertThat(repository.claim("evidence:asset:123", NOW.plusSeconds(30), 18)).isEmpty();
    assertThat(repository.claim("evidence:asset:456", NOW.plusSeconds(30), 2)).isEmpty();
    assertThat(repository.claim("evidence:asset:123", NOW.plusSeconds(3602), 18)).isPresent();
  }

  @Test
  void heldAssetsAreSharedAndOlderTargetsGetTheirTurnAfterMacroTargets() {
    var asset =
        entityManager.persist(
            Asset.listedStock(
                "삼성전자", "005930", StockMarket.KOSPI, null, LocalDate.of(2026, 11, 25)));
    var other =
        entityManager.persist(
            Asset.listedStock(
                "SK하이닉스", "000660", StockMarket.KOSPI, null, LocalDate.of(2026, 11, 25)));
    entityManager.persist(
        Asset.listedStock("미보유", "999999", StockMarket.KOSPI, null, LocalDate.of(2026, 11, 25)));
    hold(asset);
    hold(asset);
    hold(other);
    entityManager.flush();
    var targets = repository.targets(10);
    assertThat(targets)
        .extracting(PortfolioNewsTarget::key)
        .containsExactly(
            "macro:KR", "macro:US", "asset:" + asset.getId(), "asset:" + other.getId());
    var id = repository.claim("asset:" + asset.getId(), NOW, 18).orElseThrow();
    repository.complete(id, PortfolioNewsCollection.collected(List.of(), Map.of()), NOW);
    assertThat(repository.targets(3))
        .extracting(PortfolioNewsTarget::key)
        .containsExactly("macro:KR", "macro:US", "asset:" + other.getId());
  }

  @Test
  void attemptsConsumeDailyBudgetIncludingFailuresAndResetAtKoreanMidnight() {
    var id = repository.claim("macro:KR", NOW, 1).orElseThrow();
    assertThat(repository.claim("macro:US", NOW, 10)).isEmpty();
    repository.complete(id, PortfolioNewsCollection.failed("COLLECTION_FAILED"), NOW);
    assertThat(repository.claim("macro:US", NOW, 1)).isEmpty();
    assertThat(repository.claim("macro:KR", NOW.plusSeconds(120), 1)).isEmpty();
    assertThat(repository.claim("macro:US", NOW.plusSeconds(120), 1)).isPresent();
  }

  @Test
  void expiredReservationCannotOverwriteANewerRun() {
    var old = repository.claim("macro:KR", NOW, 10).orElseThrow();
    assertThat(repository.claim("macro:US", NOW.plusSeconds(301), 10)).isPresent();
    assertThat(repository.complete(old, collected("original"), NOW.plusSeconds(302))).isFalse();
    assertThat(
            jdbc.sql("SELECT status FROM portfolio_news_collection_runs WHERE id=:id")
                .param("id", old)
                .query(String.class)
                .single())
        .isEqualTo("FAILED");
    assertThat(count("portfolio_news_sources")).isZero();
  }

  @Test
  void repeatedSourcesAreDeduplicatedButRevisionsAndLastSeenArePreserved() {
    var first = repository.claim("macro:KR", NOW, 10).orElseThrow();
    repository.complete(first, collected("original"), NOW);
    var second = repository.claim("macro:US", NOW.plusSeconds(1), 10).orElseThrow();
    repository.complete(second, collected("original"), NOW.plusSeconds(1));
    assertThat(count("portfolio_news_sources")).isEqualTo(1);
    assertThat(
            jdbc.sql("SELECT last_collected_at FROM portfolio_news_sources")
                .query((rs, row) -> rs.getTimestamp(1).toInstant())
                .single())
        .isEqualTo(NOW.plusSeconds(1));
    var third = repository.claim("asset:1", NOW.plusSeconds(2), 10).orElseThrow();
    repository.complete(third, collected("correction"), NOW.plusSeconds(2));
    assertThat(count("portfolio_news_sources")).isEqualTo(2);
    assertThat(
            jdbc.sql("SELECT jsonb_array_length(source_keys) FROM portfolio_news_collection_runs")
                .query(Integer.class)
                .list())
        .containsOnly(1);
    repository.deleteExpired(NOW.plusSeconds(2));
    assertThat(count("portfolio_news_collection_runs")).isEqualTo(1);
    assertThat(count("portfolio_news_sources")).isEqualTo(1);
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void concurrentWorkersReserveOnlyOneExternalCall() throws Exception {
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var one =
          workers.submit(
              () -> {
                start.await();
                return repository.claim("macro:KR", NOW, 18);
              });
      var two =
          workers.submit(
              () -> {
                start.await();
                return repository.claim("macro:US", NOW, 18);
              });
      start.countDown();
      assertThat(
              List.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS)).stream()
                  .filter(Optional::isPresent)
                  .count())
          .isEqualTo(1);
      assertThat(count("portfolio_news_collection_runs")).isEqualTo(1);
    }
  }

  private PortfolioNewsCollection collected(String body) {
    var url = "https://example.com/article";
    return PortfolioNewsCollection.collected(
        List.of(url),
        Map.of(url, Optional.of(new PortfolioAnalysisSourceDocument("title", body, null))));
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }

  private void hold(Asset asset) {
    var key = UUID.randomUUID().toString();
    var member =
        entityManager.persist(
            Member.createGoogleMember(key, key + "@example.invalid", key.substring(0, 12), null));
    var portfolio = entityManager.persist(Portfolio.create(member));
    entityManager.persist(new PortfolioHolding(portfolio, asset, 1L, new BigDecimal("100")));
  }
}
