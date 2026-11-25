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
  }
}
