package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.grit.daynomy.market.domain.asset.*;
import org.grit.daynomy.portfolio.ai.*;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.PortfolioAssetAnalysisRepository;
import org.junit.jupiter.api.Test;

class PortfolioGroundedCacheTest {
  private final PortfolioAssetAnalysisRepository repository =
      mock(PortfolioAssetAnalysisRepository.class);
  private final PortfolioAnalysisAiClient ai = mock(PortfolioAnalysisAiClient.class);
  private final PortfolioGroundedInputService inputs = mock(PortfolioGroundedInputService.class);
  private final PortfolioAssetAnalysisService service =
      new PortfolioAssetAnalysisService(repository, ai, "model", Duration.ofMinutes(30), inputs);

  @Test
  void identicalInputsReuseCacheButChangedPriceDoesNot() {
    var first = target(PortfolioAnalysisPriceContext.Status.UNAVAILABLE);
    var changed = target(PortfolioAnalysisPriceContext.Status.STALE_PRICE);
    when(inputs.prepareForAnalysis(anyList()))
        .thenReturn(List.of(first), List.of(first), List.of(changed));
    var stored = new HashMap<String, PortfolioAssetAnalysis>();
    when(repository.findAllByAssetNameInAndAnalysisVersionAndModelAndExpiresAtAfter(
            anyList(), anyString(), anyString(), any()))
        .thenAnswer(
            call ->
                stored.containsKey(call.getArgument(1))
                    ? List.of(stored.get(call.getArgument(1)))
                    : List.of());
    when(ai.analyze(anyList())).thenReturn(result("verified"));
    doAnswer(
            call -> {
              var saved = mock(PortfolioAssetAnalysis.class);
              when(saved.getAssetName()).thenReturn("Acme");
              when(saved.getSnapshot()).thenReturn(result("verified").impacts().getFirst());
              stored.put(call.getArgument(1), saved);
              return null;
            })
        .when(repository)
        .upsert(anyString(), anyString(), anyString(), anyString(), any(), any());
    for (int i = 0; i < 3; i++) service.analyze(List.of(new PortfolioAnalysisTarget("Acme")));
    verify(ai, times(2)).analyze(anyList());
    assertThat(stored.keySet())
        .containsExactlyInAnyOrder(
            first.context().cacheVersion(), changed.context().cacheVersion());
    assertThat(first.context().cacheVersion()).hasSizeLessThanOrEqualTo(100);
  }

  @Test
  void newInputsDoNotWaitForAnOlderInFlightAnalysis() throws Exception {
    var first = target(PortfolioAnalysisPriceContext.Status.UNAVAILABLE);
    var next = target(PortfolioAnalysisPriceContext.Status.STALE_PRICE);
    when(inputs.prepareForAnalysis(anyList())).thenReturn(List.of(first), List.of(next));
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(ai.analyze(anyList()))
        .thenAnswer(
            call -> {
              List<PortfolioAnalysisTarget> targets = call.getArgument(0);
              if (targets.getFirst().equals(first)) {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS))
                  throw new IllegalStateException("test timeout");
                return result("old");
              }
              return result("new");
            });
    try (var pool = Executors.newFixedThreadPool(2)) {
      var old = pool.submit(() -> service.analyze(List.of(new PortfolioAnalysisTarget("Acme"))));
      assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
      try {
        var fresh =
            pool.submit(() -> service.analyze(List.of(new PortfolioAnalysisTarget("Acme"))));
        assertThat(fresh.get(2, TimeUnit.SECONDS).impacts().getFirst().issueSummary())
            .isEqualTo("new");
      } finally {
        release.countDown();
      }
      assertThat(old.get(2, TimeUnit.SECONDS).impacts().getFirst().issueSummary()).isEqualTo("old");
    }
    verify(ai, times(2)).analyze(anyList());
  }

  private PortfolioAnalysisTarget target(PortfolioAnalysisPriceContext.Status status) {
    var empty = new PortfolioNewsEvidence.Group(List.of(), false, false);
    return new PortfolioAnalysisTarget(
        "Acme",
        new PortfolioGroundedAnalysisInput(
            1L,
            "NAME",
            LocalDate.of(2026, 11, 26),
            empty,
            empty,
            PortfolioAnalysisPriceContext.unavailable(status)));
  }

  private PortfolioAnalysisResult result(String summary) {
    var source = new PortfolioAnalysisResult.Source("title", "https://example.com/article");
    var impact =
        new PortfolioAnalysisResult.AssetImpactResult(
            "Acme",
            ImpactDirection.POSITIVE,
            ImpactLevel.MEDIUM,
            summary,
            "반응이에요.",
            "확인해요.",
            "근거예요.",
            "인용이에요.",
            List.of(source),
            1);
    return new PortfolioAnalysisResult("", List.of(impact), List.of(source));
  }
}
