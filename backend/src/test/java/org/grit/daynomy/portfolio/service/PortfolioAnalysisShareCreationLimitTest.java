package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.portfolio.dto.PortfolioAnalysisShareDto;
import org.grit.daynomy.portfolio.exception.PortfolioErrorCode;
import org.grit.daynomy.portfolio.repository.PortfolioAnalysisShareRepository;
import org.grit.daynomy.portfolio.repository.PortfolioHoldingRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;

class PortfolioAnalysisShareCreationLimitTest {
  @ParameterizedTest
  @NullSource
  @ValueSource(longs = 7)
  void limitedCreationDoesNotLoadHoldingsPricesOrSaveSnapshot(Long analysisId) {
    var clock = Clock.fixed(Instant.parse("2026-11-16T00:00:00Z"), ZoneOffset.UTC);
    var limiter = new PortfolioAnalysisShareRateLimiter(clock, 120, 1);
    limiter.acquireWrite(1L);
    var holdings = mock(PortfolioHoldingRepository.class);
    var calculation = mock(PortfolioCalculationService.class);
    var shares = mock(PortfolioAnalysisShareRepository.class);
    var snapshots = mock(PortfolioAnalysisShareSnapshotFactory.class);
    var transactions = mock(PlatformTransactionManager.class);
    var service =
        new PortfolioAnalysisShareService(
            shares,
            null,
            null,
            holdings,
            null,
            calculation,
            null,
            limiter,
            null,
            clock,
            transactions,
            snapshots,
            null);
    assertThatThrownBy(
            () ->
                service.create(
                    1L,
                    new PortfolioAnalysisShareDto.CreateRequest(
                        analysisId, "의견 요청", List.of("삼성전자"))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            exception ->
                assertThat(exception.errorCode())
                    .isEqualTo(PortfolioErrorCode.PORTFOLIO_ANALYSIS_SHARE_RATE_LIMITED));
    verifyNoInteractions(holdings, calculation, shares, snapshots, transactions);
  }
}
