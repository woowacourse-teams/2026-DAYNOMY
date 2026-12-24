package org.grit.daynomy.portfolio.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "portfolio.analysis.collection.enabled", havingValue = "true")
public class PortfolioNewsCollectionScheduler {
  private final PortfolioNewsCollectionService service;
  private final PortfolioNewsEventService events;
  private final PortfolioAssetIdentityService identities;

  @Scheduled(cron = "${portfolio.analysis.collection.cron:0 0 7,13,19 * * *}", zone = "Asia/Seoul")
  public void collect() {
    try {
      service.collect();
    } catch (RuntimeException failure) {
      log.atWarn()
          .addKeyValue("event", "portfolio.news.collection.failed")
          .addKeyValue("errorType", failure.getClass().getSimpleName())
          .log("포트폴리오 뉴스 수집 작업 실패");
    }
    // 이번 수집이 실패해도 앞서 확보한 미처리 원문은 처리할 수 있다.
    try {
      events.processPending();
    } catch (RuntimeException failure) {
      log.atWarn()
          .addKeyValue("event", "portfolio.news.events.failed")
          .addKeyValue("errorType", failure.getClass().getSimpleName())
          .log("포트폴리오 사건 처리 작업 실패");
    }
    try {
      identities.resolve();
    } catch (RuntimeException failure) {
      log.atWarn()
          .addKeyValue("event", "portfolio.identity.failed")
          .addKeyValue("errorType", failure.getClass().getSimpleName())
          .log("포트폴리오 자산 연결 작업 실패");
    }
  }
}
