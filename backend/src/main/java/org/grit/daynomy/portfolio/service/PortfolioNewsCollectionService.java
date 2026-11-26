package org.grit.daynomy.portfolio.service;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisDocumentClient;
import org.grit.daynomy.portfolio.ai.PortfolioNewsSearchClient;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.grit.daynomy.portfolio.repository.PortfolioNewsCollectionRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class PortfolioNewsCollectionService {
  // HTTP 연결·응답 대기와 원문 수집 예산을 확보한 경우에만 다음 검색을 시작한다.
  private static final Duration TARGET_BUDGET = Duration.ofSeconds(30);
  private final PortfolioNewsSearchClient search;
  private final PortfolioAnalysisDocumentClient documents;
  private final PortfolioNewsCollectionRepository repository;
  private final PortfolioNewsCollectionSettings settings;
  private final Clock clock;

  @Autowired
  public PortfolioNewsCollectionService(
      PortfolioNewsSearchClient search,
      PortfolioAnalysisDocumentClient documents,
      PortfolioNewsCollectionRepository repository,
      PortfolioNewsCollectionSettings settings) {
    this(search, documents, repository, settings, Clock.systemUTC());
  }

  PortfolioNewsCollectionService(
      PortfolioNewsSearchClient search,
      PortfolioAnalysisDocumentClient documents,
      PortfolioNewsCollectionRepository repository,
      PortfolioNewsCollectionSettings settings,
      Clock clock) {
    this.search = search;
    this.documents = documents;
    this.repository = repository;
    this.settings = settings;
    this.clock = clock;
  }

  public void collect() {
    long deadline = System.nanoTime() + settings.maxDuration().toNanos();
    repository.deleteExpired(clock.instant().minus(settings.retention()));
    for (var target : repository.targets(settings.maxTargets())) {
      if (Thread.currentThread().isInterrupted()
          || deadline - System.nanoTime() < TARGET_BUDGET.toNanos()) break;
      collect(target);
    }
  }

  public PortfolioNewsCollection collect(PortfolioNewsTarget target) {
    var claim = repository.claim(target.key(), clock.instant(), settings.dailyLimit());
    if (claim.isEmpty()) return PortfolioNewsCollection.failed("COLLECTION_NOT_RESERVED");
    long started = System.nanoTime();
    PortfolioNewsCollection result;
    try {
      var urls =
          search.search(target, clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate());
      result =
          PortfolioNewsCollection.collected(
              urls, urls.isEmpty() ? Map.of() : documents.fetchAll(urls));
    } catch (RuntimeException failure) {
      // 예외 본문·요청·원문은 기록하지 않는다. 중단도 뉴스 없음으로 처리하지 않는다.
      result = PortfolioNewsCollection.failed("COLLECTION_FAILED");
    }
    repository.complete(claim.get(), result, clock.instant());
    log.atInfo()
        .addKeyValue("event", "portfolio.news.collection.completed")
        .addKeyValue("runId", claim.get())
        .addKeyValue("outcome", result.status().name())
        .addKeyValue("candidateCount", result.candidateCount())
        .addKeyValue("collectedCount", result.sources().size())
        .addKeyValue("failureReason", result.failureReason())
        .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        .log("포트폴리오 뉴스 원문 수집 종료");
    return result;
  }
}
