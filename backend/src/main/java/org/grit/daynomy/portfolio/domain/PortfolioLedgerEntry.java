package org.grit.daynomy.portfolio.domain;

import java.math.BigDecimal;
import org.grit.daynomy.asset.domain.Asset;

/** 원장 재생에 필요한 값. 저장 이력과 조회 전용 값이 같은 계산 규칙을 사용한다. */
public interface PortfolioLedgerEntry {
  Asset getAsset();

  PortfolioHoldingChangeType getChangeType();

  long getQuantity();

  BigDecimal getAveragePurchasePrice();

  BigDecimal getNativeAveragePurchasePrice();

  Long getTransactionQuantity();

  BigDecimal getUnitPrice();

  BigDecimal getFee();

  BigDecimal getTax();

  BigDecimal getExchangeRate();
}
