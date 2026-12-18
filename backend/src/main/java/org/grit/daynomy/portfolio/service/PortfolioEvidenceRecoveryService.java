package org.grit.daynomy.portfolio.service;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisTarget;
import org.grit.daynomy.portfolio.domain.PortfolioAssetIdentity;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.grit.daynomy.portfolio.repository.PortfolioAssetIdentityRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 요청당 한 종목만 보완하며 예약·일일 한도와 원문 검증은 정기 수집과 공유한다. */
@Slf4j
@Service
public class PortfolioEvidenceRecoveryService {
  private final PortfolioNewsCollectionService collections;
  private final PortfolioNewsEventService events;
  private final PortfolioAssetIdentityRepository identities;
  private final Clock clock;
  private final boolean enabled;

  public PortfolioEvidenceRecoveryService(
      PortfolioNewsCollectionService collections,
      PortfolioNewsEventService events,
      PortfolioAssetIdentityRepository identities,
      Clock clock,
      @Value(
              "${portfolio.analysis.recovery.enabled:${portfolio.analysis.collection.enabled:false}}")
          boolean enabled,
      @Value("${portfolio.analysis.events.enabled:${portfolio.analysis.collection.enabled:false}}")
          boolean eventsEnabled) {
    this.collections = collections;
    this.events = events;
    this.identities = identities;
    this.clock = clock;
    this.enabled = enabled && eventsEnabled;
  }

  // 반환한 종목만 다시 조회한다. 실패해도 이미 선택한 다른 종목의 입력은 보존한다.
  public Long recover(List<PortfolioAnalysisTarget> targets) {
    if (!enabled || Thread.currentThread().isInterrupted()) return null;
    var candidates =
        targets.stream()
            .filter(t -> t.context() != null && t.context().assetId() != null)
            .filter(
                t ->
                    t.context().direct().events().isEmpty()
                        || t.context().direct().pendingSourceUpdates()
                        || t.context().direct().undatedSources())
            .toList();
    if (candidates.isEmpty()) return null;
    long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    for (var candidate : candidates) {
      long assetId = candidate.context().assetId();
      try {
        var assets = identities.assets();
        var asset = assets.stream().filter(a -> a.id() == assetId).findFirst();
        if (asset.isEmpty()) continue;
        var selected = asset.get();
        var query =
            selected.name()
                + " / "
                + Objects.toString(selected.nameKo(), "")
                + " ("
                + selected.market()
                + ": "
                + selected.code()
                + ") 주요 사건 및 정정";
        if (Thread.currentThread().isInterrupted()
            || deadline - System.nanoTime() < Duration.ofSeconds(30).toNanos()) return null;
        // 읽을 수 있는 원문이라도 사건 추출·선별 후 근거가 없을 수 있다. 정기 수집과 별도
        // 쿨다운을 사용하되 전역 실행 잠금·일일 한도와 복구 자체의 1시간 제한은 유지한다.
        var result =
            collections.collect(
                new PortfolioNewsTarget("evidence:asset:" + assetId, query), deadline);
        // 예약되지 않은 종목은 외부 호출을 소비하지 않았다. 같은 요청 예산 안에서 다음 종목을 확인한다.
        if ("COLLECTION_NOT_RESERVED".equals(result.failureReason())) continue;
        // 원문 수집 실패 시 예산을 예약해 검색을 1회 보완하고, 확보한 최대 3개 중 2개만 추출한다. 시간 부족 시 남은 원문은 정기 처리한다.
        var extracted =
            events.processSources(result.sources().stream().limit(2).toList(), deadline);
        for (var event : extracted) {
          var match =
              event.kind() == org.grit.daynomy.portfolio.domain.PortfolioNewsEvent.Kind.MACRO
                  ? new PortfolioAssetIdentity.Match(null, "MACRO")
                  : PortfolioAssetIdentity.match(event.subject(), assets);
          identities.record(
              new PortfolioAssetIdentityRepository.Subject(
                  event.key(), event.subject(), event.kind().name()),
              match,
              clock.instant());
          for (var company : identities.relatedCompanies(event.key())) {
            identities.record(
                company, PortfolioAssetIdentity.match(company.subject(), assets), clock.instant());
          }
        }
        log.atInfo()
            .addKeyValue("event", "portfolio.analysis.recovery.completed")
            .addKeyValue("assetId", assetId)
            .addKeyValue("outcome", result.status().name())
            .addKeyValue("failureReason", result.failureReason())
            .addKeyValue("extractedEventCount", extracted.size())
            .log("포트폴리오 분석 근거 보완 종료");
      } catch (RuntimeException failure) {
        log.atWarn()
            .addKeyValue("event", "portfolio.analysis.recovery.failed")
            .addKeyValue("assetId", assetId)
            .addKeyValue("errorType", failure.getClass().getSimpleName())
            .log("포트폴리오 분석 근거 보완 실패");
      }
      return assetId;
    }
    return null;
  }
}
