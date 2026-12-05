package org.grit.daynomy.portfolio.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.grit.daynomy.asset.domain.Asset;
import org.grit.daynomy.asset.domain.StockMarket;
import org.grit.daynomy.member.domain.Member;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.service.PortfolioLedgerCalculator;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.hibernate.Hibernate;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PortfolioLedgerReadRepository.class)
class PortfolioLedgerReadRepositoryTest extends SharedDatabaseTest {
  @Autowired private TestEntityManager em;
  @Autowired private PortfolioHoldingHistoryRepository histories;
  @Autowired private PortfolioLedgerReadRepository ledgerReads;

  @Test
  void readsFlushedUncommittedLedgerInTheSameOrderWithoutLoadingAssetsOrManagingHistory() {
    Portfolio owner = portfolio();
    Portfolio other = portfolio();
    Asset domestic = asset(StockMarket.KOSPI);
    Asset usd = asset(StockMarket.NASDAQ);
    LocalDate day = LocalDate.of(2026, 9, 1);
    for (var type :
        List.of(
            PortfolioHoldingChangeType.OPENING_BALANCE,
            PortfolioHoldingChangeType.ADJUSTED,
            PortfolioHoldingChangeType.ADDED,
            PortfolioHoldingChangeType.UPDATED)) {
      em.persist(
          new PortfolioHoldingHistory(
              owner,
              domestic,
              type,
              5,
              new BigDecimal("100.00"),
              day,
              null,
              null,
              BigDecimal.ZERO,
              BigDecimal.ZERO));
    }
    trade(owner, domestic, PortfolioHoldingChangeType.BUY, day, 2, "110.1234", "1");
    trade(owner, usd, PortfolioHoldingChangeType.BUY, day, 2, "100.1234", "1300.123456");
    trade(owner, domestic, PortfolioHoldingChangeType.SELL, day.plusDays(1), 1, "120.4321", "1");
    trade(
        owner, usd, PortfolioHoldingChangeType.SELL, day.plusDays(1), 1, "110.4321", "1400.123456");
    em.persist(
        new PortfolioHoldingHistory(
            owner,
            domestic,
            PortfolioHoldingChangeType.REMOVED,
            0,
            BigDecimal.ZERO,
            day.plusDays(2),
            null,
            null,
            BigDecimal.ZERO,
            BigDecimal.ZERO));
    trade(other, usd, PortfolioHoldingChangeType.BUY, day, 99, "200", "1300");
    em.flush();
    // 같은 날짜·생성 시각에서도 id가 원장 순서를 결정해야 한다.
    em.getEntityManager()
        .createNativeQuery(
            "update portfolio_holding_histories set created_at = '2026-09-01T00:00:00Z'")
        .executeUpdate();
    Long portfolioId = owner.getId();
    em.clear();
    List<PortfolioHoldingHistory> entities =
        histories.findOrderedWithAssetsByPortfolioId(portfolioId);
    var calculator = new PortfolioLedgerCalculator();
    var expected = calculator.replay(entities);
    var expectedRows =
        entities.stream()
            .map(
                e ->
                    tuple(
                        e.getAsset().getId(),
                        e.getChangeType(),
                        e.getQuantity(),
                        e.getAveragePurchasePrice(),
                        e.getNativeAveragePurchasePrice(),
                        e.getTransactionQuantity(),
                        e.getUnitPrice(),
                        e.getFee(),
                        e.getTax(),
                        e.getExchangeRate()))
            .toList();
    em.clear();

    // 아직 커밋하지 않은 JPA 쓰기가 보여야 한다. 다른 연결이라면 이 조회는 빈 결과가 된다.
    List<PortfolioLedgerEntry> values = ledgerReads.findOrderedByPortfolioId(portfolioId);

    assertThat(values)
        .extracting(
            e -> e.getAsset().getId(),
            PortfolioLedgerEntry::getChangeType,
            PortfolioLedgerEntry::getQuantity,
            PortfolioLedgerEntry::getAveragePurchasePrice,
            PortfolioLedgerEntry::getNativeAveragePurchasePrice,
            PortfolioLedgerEntry::getTransactionQuantity,
            PortfolioLedgerEntry::getUnitPrice,
            PortfolioLedgerEntry::getFee,
            PortfolioLedgerEntry::getTax,
            PortfolioLedgerEntry::getExchangeRate)
        .containsExactlyElementsOf(expectedRows);
    var actual = calculator.replay(values);
    assertThat(actual.realizedProfitLoss()).isEqualTo(expected.realizedProfitLoss());
    assertThat(actual.positions().keySet())
        .containsExactlyInAnyOrderElementsOf(expected.positions().keySet());
    actual
        .positions()
        .forEach(
            (id, position) -> {
              var original = expected.positions().get(id);
              assertThat(position.quantity()).isEqualTo(original.quantity());
              assertThat(position.averagePurchasePrice())
                  .isEqualTo(original.averagePurchasePrice());
              assertThat(position.nativeAveragePurchasePrice())
                  .isEqualTo(original.nativeAveragePurchasePrice());
            });
    assertThat(values).allSatisfy(e -> assertThat(Hibernate.isInitialized(e.getAsset())).isFalse());
    assertThat(em.getEntityManager().unwrap(Session.class).getStatistics().getEntityCount())
        .isZero();
  }

  private Portfolio portfolio() {
    String key = UUID.randomUUID().toString();
    return em.persist(
        Portfolio.create(
            em.persist(
                Member.createGoogleMember(
                    key, key + "@example.invalid", key.substring(0, 12), null))));
  }

  private Asset asset(StockMarket market) {
    String key = UUID.randomUUID().toString();
    return em.persist(
        Asset.listedStock(
            "원장 조회",
            key,
            market,
            market == StockMarket.KOSPI ? "KR" + key.replace("-", "").substring(0, 10) : null,
            LocalDate.of(2026, 9, 1)));
  }

  private void trade(
      Portfolio p,
      Asset asset,
      PortfolioHoldingChangeType type,
      LocalDate day,
      long quantity,
      String price,
      String rate) {
    var row =
        new PortfolioHoldingHistory(
            p,
            asset,
            type,
            0,
            BigDecimal.ZERO,
            day,
            quantity,
            new BigDecimal(price),
            new BigDecimal("1.23"),
            new BigDecimal("2.34"));
    row.applyExchangeRate(new BigDecimal(rate));
    em.persist(row);
  }
}
