package org.grit.daynomy.portfolio.ai;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.grit.daynomy.market.domain.asset.ImpactDirection;
import org.grit.daynomy.market.domain.asset.ImpactLevel;
import org.junit.jupiter.api.Test;

class PortfolioAnalysisLiveEvaluationTest {
  @Test
  void matchedButUnselectedEventsAreNotReadyForAnalysis() {
    assertThat(
            PortfolioAnalysisLiveEvaluation.classify(
                Map.of("matchedEvents", 2, "selectedDirectEvents", 0)))
        .isEqualTo("NO_SELECTED_EVIDENCE");
    assertThat(
            PortfolioAnalysisLiveEvaluation.classify(
                Map.of("matchedEvents", 2, "selectedDirectEvents", 1)))
        .isEqualTo("PREPARED_REQUIRES_REVIEW");
  }

  @Test
  void emptyAndUnsupportedResultsAreNotSuccessfulFastAnalyses() {
    assertThat(PortfolioAnalysisLiveEvaluation.classify(result(List.of())))
        .isEqualTo("INSUFFICIENT_EVIDENCE");
    assertThat(PortfolioAnalysisLiveEvaluation.classify(result(List.of(impact(false)))))
        .isEqualTo("INSUFFICIENT_EVIDENCE");
  }

  @Test
  void mixedResultsKeepTheFailedAssetInTheDenominator() {
    assertThat(
            PortfolioAnalysisLiveEvaluation.classify(result(List.of(impact(true), impact(false)))))
        .isEqualTo("PARTIAL_REQUIRES_REVIEW");
  }

  @Test
  void validatedOutputStillRequiresSemanticQualityReview() {
    assertThat(PortfolioAnalysisLiveEvaluation.classify(result(List.of(impact(true)))))
        .isEqualTo("ANALYZED_REQUIRES_REVIEW");
  }

  @Test
  void successfulSearchWithoutMatchedEvidenceIsNotSuccessfulPreparation() {
    assertThat(PortfolioAnalysisLiveEvaluation.classify(Map.of("matchedEvents", 0)))
        .isEqualTo("NO_MATCHED_EVIDENCE");
    assertThat(PortfolioAnalysisLiveEvaluation.classify(Map.of("matchedEvents", 1)))
        .isEqualTo("PREPARED_REQUIRES_REVIEW");
  }

  private PortfolioAnalysisResult result(List<PortfolioAnalysisResult.AssetImpactResult> impacts) {
    return new PortfolioAnalysisResult("", impacts, List.of());
  }

  private PortfolioAnalysisResult.AssetImpactResult impact(boolean supported) {
    return new PortfolioAnalysisResult.AssetImpactResult(
        "Acme",
        supported ? ImpactDirection.POSITIVE : null,
        supported ? ImpactLevel.MEDIUM : null,
        "summary",
        "reaction",
        "outlook",
        "reason",
        "quote",
        supported
            ? List.of(new PortfolioAnalysisResult.Source("title", "https://example.com/article"))
            : List.of(),
        1);
  }
}
