package org.grit.daynomy.portfolio.service;

import java.time.Clock;
import java.time.ZoneId;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisTarget;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.PortfolioAssetIdentityRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class PortfolioGroundedInputService {
  private final PortfolioAssetIdentityRepository identities;
  private final PortfolioNewsEvidenceService evidence;
  private final PortfolioAnalysisPriceService prices;
  private final Clock clock;
  private final boolean enabled;
  private final PortfolioEvidenceRecoveryService recovery;

  public PortfolioGroundedInputService(
      PortfolioAssetIdentityRepository identities,
      PortfolioNewsEvidenceService evidence,
      PortfolioAnalysisPriceService prices,
      Clock clock,
      boolean enabled) {
    this(identities, evidence, prices, clock, enabled, null);
  }

  @Autowired
  public PortfolioGroundedInputService(
      PortfolioAssetIdentityRepository identities,
      PortfolioNewsEvidenceService evidence,
      PortfolioAnalysisPriceService prices,
      Clock clock,
      @Value(
              "${portfolio.analysis.grounded.enabled:${portfolio.analysis.collection.enabled:false}}")
          boolean enabled,
      PortfolioEvidenceRecoveryService recovery) {
    this.identities = identities;
    this.evidence = evidence;
    this.prices = prices;
    this.clock = clock;
    this.enabled = enabled;
    this.recovery = recovery;
  }

  public List<PortfolioAnalysisTarget> prepare(List<PortfolioAnalysisTarget> targets) {
    if (!enabled || targets.isEmpty() || targets.stream().allMatch(t -> t.context() != null))
      return targets;
    try {
      return read(targets);
    } catch (DataAccessException failure) {
      log.warn("공통 분석 입력 조회 실패: targetCount={}", targets.size());
      var unavailable = new PortfolioNewsEvidence.Group(List.of(), true, false);
      var today = clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
      return targets.stream()
          .map(
              t ->
                  new PortfolioAnalysisTarget(
                      t.assetName(),
                      new PortfolioGroundedAnalysisInput(
                          null,
                          "LOOKUP_FAILED",
                          today,
                          unavailable,
                          unavailable,
                          PortfolioAnalysisPriceContext.unavailable(
                              PortfolioAnalysisPriceContext.Status.LOOKUP_FAILED))))
          .toList();
    }
  }

  public List<PortfolioAnalysisTarget> prepareForAnalysis(List<PortfolioAnalysisTarget> targets) {
    var prepared = prepare(targets);
    if (!enabled || recovery == null || targets.stream().allMatch(t -> t.context() != null))
      return prepared;
    Long recovered = recovery.recover(prepared);
    if (recovered == null) return prepared;
    PortfolioNewsEvidence selected;
    try {
      selected = evidence.select(List.of(recovered));
    } catch (DataAccessException failure) {
      log.warn("보완된 분석 근거 조회 실패: assetId={}", recovered);
      var old =
          prepared.stream()
              .filter(t -> recovered.equals(t.context().assetId()))
              .findFirst()
              .orElseThrow()
              .context();
      var retained =
          new PortfolioNewsEvidence.Group(
              old.direct().events(), true, old.direct().undatedSources());
      selected = new PortfolioNewsEvidence(Map.of(recovered, retained), old.macro());
    }
    var refreshed = selected;
    return prepared.stream()
        .map(
            target -> {
              var old = target.context();
              if (old == null || !recovered.equals(old.assetId())) return target;
              return new PortfolioAnalysisTarget(
                  target.assetName(),
                  new PortfolioGroundedAnalysisInput(
                      old.assetId(),
                      old.identityStatus(),
                      old.asOfDate(),
                      refreshed
                          .assets()
                          .getOrDefault(
                              recovered, new PortfolioNewsEvidence.Group(List.of(), false, false)),
                      refreshed.macro(),
                      old.price()));
            })
        .toList();
  }

  private List<PortfolioAnalysisTarget> read(List<PortfolioAnalysisTarget> targets) {
    var assets = identities.assets();
    var matches = new LinkedHashMap<String, PortfolioAssetIdentity.Match>();
    var resolved = new LinkedHashMap<String, Long>();
    for (var target : targets) {
      var match = PortfolioAssetIdentity.match(target.assetName(), assets);
      matches.put(target.assetName(), match);
      if (match.assetId() != null) resolved.put(target.assetName(), match.assetId());
    }
    var selected = evidence.select(resolved.values().stream().distinct().toList());
    var priceContexts = prices.lookupResolved(resolved);
    var empty = new PortfolioNewsEvidence.Group(List.of(), false, false);
    var today = clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
    return targets.stream()
        .map(
            target -> {
              var match = matches.get(target.assetName());
              var unavailable =
                  PortfolioAnalysisPriceContext.unavailable(
                      match.kind().equals("AMBIGUOUS")
                          ? PortfolioAnalysisPriceContext.Status.AMBIGUOUS_ASSET
                          : PortfolioAnalysisPriceContext.Status.UNAVAILABLE);
              return new PortfolioAnalysisTarget(
                  target.assetName(),
                  new PortfolioGroundedAnalysisInput(
                      match.assetId(),
                      match.kind(),
                      today,
                      selected.assets().getOrDefault(match.assetId(), empty),
                      match.assetId() == null ? empty : selected.macro(),
                      priceContexts.getOrDefault(target.assetName(), unavailable)));
            })
        .toList();
  }
}
