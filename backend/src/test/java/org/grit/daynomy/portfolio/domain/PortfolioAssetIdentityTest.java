package org.grit.daynomy.portfolio.domain;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class PortfolioAssetIdentityTest {
  private final PortfolioAssetIdentity nvidia =
      new PortfolioAssetIdentity(
          1, "NVIDIA Corporation", "엔비디아", "NVDA", "NASDAQ", List.of("NVIDIA"));

  @Test
  void normalizesRegisteredNamesAndVerifiedAliasesWithoutSubstringOrTickerMatching() {
    for (var name : List.of(" NVIDIA   CORPORATION ", "엔 비디아", "nvidia", "ＮＶＩＤＩＡ"))
      assertThat(PortfolioAssetIdentity.match(name, List.of(nvidia)).assetId()).isEqualTo(1L);
    for (var name : List.of("NVDA", "NVID", "NVIDIA supplier", "엔비디아 협력사"))
      assertThat(PortfolioAssetIdentity.match(name, List.of(nvidia)).kind()).isEqualTo("UNMATCHED");
  }

  @Test
  void collisionsAcrossNamesAndAliasesAreNeverAutomaticallyResolved() {
    var other = new PortfolioAssetIdentity(2, "N VIDIA", null, "OTHER", "NYSE", List.of());
    assertThat(PortfolioAssetIdentity.match("NVIDIA", List.of(nvidia, other)).kind())
        .isEqualTo("AMBIGUOUS");
    assertThat(PortfolioAssetIdentity.match("", List.of(nvidia)))
        .isEqualTo(new PortfolioAssetIdentity.Match(null, "UNMATCHED"));
  }

  @Test
  void acceptsOnlyExplicitAliasAndExactExchangeTickerPairFromBody() {
    assertThat(nvidia.evidence("NVDA", doc("NVDA(NASDAQ: NVDA)"))).isEmpty();
    assertThat(nvidia.evidence("엔비디아", doc("엔비디아（NASDAQ： NVDA）는 실적을 발표했다.")))
        .contains("엔비디아(nasdaq: nvda)");
    for (var body :
        List.of(
            "엔비디아는 성장했다. NVIDIA (NASDAQ: NVDA)",
            "엔비디아(NYSE: NVDA)",
            "엔비디아(NASDAQ: NVDAX)",
            "가짜엔비디아(NASDAQ: NVDA)")) assertThat(nvidia.evidence("엔비디아", doc(body))).isEmpty();
    assertThat(
            nvidia.evidence(
                "엔비디아",
                new PortfolioAnalysisSourceDocument("엔비디아(NASDAQ: NVDA)", "no evidence", null)))
        .isEmpty();
  }

  private PortfolioAnalysisSourceDocument doc(String body) {
    return new PortfolioAnalysisSourceDocument("title", body, null);
  }
}
