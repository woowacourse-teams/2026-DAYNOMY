package org.grit.daynomy.portfolio.repository;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.grit.daynomy.asset.domain.Asset;
import org.grit.daynomy.portfolio.domain.PortfolioHoldingChangeType;
import org.grit.daynomy.portfolio.domain.PortfolioLedgerEntry;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class PortfolioLedgerReadRepository {
  private final NamedParameterJdbcTemplate jdbc;
  private final EntityManager entityManager;

  // 호출자는 회원 → 포트폴리오 잠금과 신규 이력 flush를 같은 트랜잭션에서 먼저 수행한다.
  @Transactional(propagation = Propagation.MANDATORY)
  public List<PortfolioLedgerEntry> findOrderedByPortfolioId(Long portfolioId) {
    Map<Long, Asset> assets = new HashMap<>();
    return jdbc.query(
        """
        SELECT asset_id, change_type, quantity, average_purchase_price,
               native_average_purchase_price, transaction_quantity, unit_price, fee, tax, exchange_rate
        FROM portfolio_holding_histories
        WHERE portfolio_id = :portfolio
        ORDER BY effective_date, created_at, id
        """,
        Map.of("portfolio", portfolioId),
        (row, index) ->
            new Entry(
                assets.computeIfAbsent(
                    row.getLong("asset_id"), id -> entityManager.getReference(Asset.class, id)),
                PortfolioHoldingChangeType.valueOf(row.getString("change_type")),
                row.getLong("quantity"),
                row.getBigDecimal("average_purchase_price"),
                row.getBigDecimal("native_average_purchase_price"),
                row.getObject("transaction_quantity", Long.class),
                row.getBigDecimal("unit_price"),
                row.getBigDecimal("fee"),
                row.getBigDecimal("tax"),
                row.getBigDecimal("exchange_rate")));
  }

  @Getter
  @RequiredArgsConstructor
  private static final class Entry implements PortfolioLedgerEntry {
    private final Asset asset;
    private final PortfolioHoldingChangeType changeType;
    private final long quantity;
    private final BigDecimal averagePurchasePrice;
    private final BigDecimal nativeAveragePurchasePrice;
    private final Long transactionQuantity;
    private final BigDecimal unitPrice;
    private final BigDecimal fee;
    private final BigDecimal tax;
    private final BigDecimal exchangeRate;
  }
}
