package org.grit.daynomy.portfolio.domain;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PortfolioGroundedAnalysisInputTest {
  private final LocalDate date = LocalDate.of(2026, 11, 26);

  @Test
  void sameInputsProduceStableVersionAndChangedNewsOrCorrectionInvalidatesIt() {
    var original = input("original fact", null, "90");
    assertThat(original.cacheVersion()).startsWith("grounded-v2-");
    assertThat(input("original fact", null, "90").cacheVersion())
        .isEqualTo(original.cacheVersion());
    assertThat(input("new fact", null, "90").cacheVersion()).isNotEqualTo(original.cacheVersion());
    assertThat(input("original fact", "Correction: revised fact", "90").cacheVersion())
        .isNotEqualTo(original.cacheVersion());
  }

  @Test
  void changedObservedPriceInvalidatesWithoutChangingNews() {
    assertThat(input("fact", null, "90").cacheVersion())
        .isNotEqualTo(input("fact", null, "95").cacheVersion());
  }

  private PortfolioGroundedAnalysisInput input(String fact, String correction, String price) {
    var source =
        new PortfolioNewsEvidence.Source(
            "source",
            "https://example.com/a",
            "title",
            date,
            fact,
            correction,
            correction == null
                ? PortfolioNewsEvent.Change.INITIAL
                : PortfolioNewsEvent.Change.CORRECTION,
            null,
            Instant.EPOCH,
            false,
            PortfolioNewsEvidence.DateBasis.PUBLICATION);
    var event =
        new PortfolioNewsEvidence.Event(
            "event", "Acme", PortfolioNewsEvent.Kind.EARNINGS, null, date, List.of(source));
    var group = new PortfolioNewsEvidence.Group(List.of(event), false, false);
    var empty = new PortfolioNewsEvidence.Group(List.of(), false, false);
    var prices =
        new PortfolioAnalysisPriceContext(
            PortfolioAnalysisPriceContext.Status.AVAILABLE,
            "USD",
            "CLOSE",
            date,
            null,
            new BigDecimal(price),
            date.minusDays(30),
            new BigDecimal("100"),
            new BigDecimal(price).subtract(new BigDecimal("100")),
            20);
    return new PortfolioGroundedAnalysisInput(1L, "NAME", date, group, empty, prices);
  }
}
