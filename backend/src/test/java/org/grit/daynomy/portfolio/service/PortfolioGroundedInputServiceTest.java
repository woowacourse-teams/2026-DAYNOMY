package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisTarget;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.PortfolioAssetIdentityRepository;
import org.junit.jupiter.api.Test;

class PortfolioGroundedInputServiceTest {
  private final PortfolioAssetIdentityRepository identities =
      mock(PortfolioAssetIdentityRepository.class);
  private final PortfolioNewsEvidenceService evidence = mock(PortfolioNewsEvidenceService.class);
  private final PortfolioAnalysisPriceService prices = mock(PortfolioAnalysisPriceService.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T15:00:00Z"), ZoneOffset.UTC);
  private final PortfolioNewsEvidence.Group empty =
      new PortfolioNewsEvidence.Group(List.of(), false, false);

  @Test
  void disabledDoesNotReadSourcesOrPrices() {
    var targets = List.of(new PortfolioAnalysisTarget("NVIDIA"));
    assertThat(service(false).prepare(targets)).isSameAs(targets);
    verifyNoInteractions(identities, evidence, prices);
  }

  @Test
  void usesVerifiedAliasAndAssetIdWithoutRepeatingNameSearchForPrices() {
    when(identities.assets())
        .thenReturn(
            List.of(
                new PortfolioAssetIdentity(
                    1, "NVIDIA Corporation", "엔비디아", "NVDA", "NASDAQ", List.of("NVIDIA"))));
    when(evidence.select(List.of(1L)))
        .thenReturn(new PortfolioNewsEvidence(Map.of(1L, empty), empty));
    var price =
        PortfolioAnalysisPriceContext.unavailable(PortfolioAnalysisPriceContext.Status.STALE_PRICE);
    when(prices.lookupResolved(Map.of("NVIDIA", 1L))).thenReturn(Map.of("NVIDIA", price));
    var result =
        service(true)
            .prepare(
                List.of(
                    new PortfolioAnalysisTarget("NVIDIA"), new PortfolioAnalysisTarget("unknown")));
    assertThat(result.getFirst().context().assetId()).isEqualTo(1L);
    assertThat(result.getFirst().context().price()).isEqualTo(price);
    assertThat(result.getFirst().context().asOfDate()).isEqualTo(LocalDate.of(2026, 11, 26));
    assertThat(result.get(1).context().assetId()).isNull();
    assertThat(result.get(1).context().identityStatus()).isEqualTo("UNMATCHED");
    verify(prices).lookupResolved(Map.of("NVIDIA", 1L));
    verifyNoMoreInteractions(prices);
    assertThat(service(true).prepare(result)).isSameAs(result);
  }

  @Test
  void lookupFailureIsNotReportedAsNoNewsOrNeutralEvidence() {
    when(identities.assets())
        .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"));
    var input =
        service(true).prepare(List.of(new PortfolioAnalysisTarget("Acme"))).getFirst().context();
    assertThat(input.identityStatus()).isEqualTo("LOOKUP_FAILED");
    assertThat(input.direct().pendingSourceUpdates()).isTrue();
    assertThat(input.direct().events()).isEmpty();
    verifyNoInteractions(evidence, prices);
  }

  private PortfolioGroundedInputService service(boolean enabled) {
    return new PortfolioGroundedInputService(identities, evidence, prices, clock, enabled);
  }
}
