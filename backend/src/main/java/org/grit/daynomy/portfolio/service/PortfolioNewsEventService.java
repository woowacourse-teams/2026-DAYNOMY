package org.grit.daynomy.portfolio.service;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.portfolio.ai.PortfolioNewsEventExtractor;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsEvent;
import org.grit.daynomy.portfolio.repository.PortfolioNewsEventRepository;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class PortfolioNewsEventService {
  private final PortfolioNewsEventExtractor extractor;
  private final PortfolioNewsEventRepository repository;
  private final PortfolioNewsCollectionSettings settings;
  private final boolean enabled;
  private final int maxSources;
  private final int dailyLimit;
  private final Clock clock;

  @Autowired
  public PortfolioNewsEventService(
      PortfolioNewsEventExtractor extractor,
      PortfolioNewsEventRepository repository,
      PortfolioNewsCollectionSettings settings,
      @Value("${portfolio.analysis.events.enabled:${portfolio.analysis.collection.enabled:false}}")
          boolean enabled,
      @Value("${portfolio.analysis.events.max-sources:18}") int maxSources,
      @Value("${portfolio.analysis.events.daily-limit:54}") int dailyLimit) {
    this(extractor, repository, settings, enabled, maxSources, dailyLimit, Clock.systemUTC());
  }

  PortfolioNewsEventService(
      PortfolioNewsEventExtractor extractor,
      PortfolioNewsEventRepository repository,
      PortfolioNewsCollectionSettings settings,
      boolean enabled,
      int maxSources,
      int dailyLimit,
      Clock clock) {
    if (maxSources < 1 || maxSources > 20 || dailyLimit < 1 || dailyLimit > 100)
      throw new IllegalArgumentException("사건 추출 호출 한도를 확인하세요.");
    this.extractor = extractor;
    this.repository = repository;
    this.settings = settings;
    this.enabled = enabled;
    this.maxSources = maxSources;
    this.dailyLimit = dailyLimit;
    this.clock = clock;
  }

  public void processPending() {
    if (!enabled) return;
    long deadline = System.nanoTime() + settings.maxDuration().toNanos();
    repository.maintain(clock.instant(), clock.instant().minus(settings.retention()));
    processSources(repository.pending(extractor.version(), clock.instant(), maxSources), deadline);
  }

  public List<PortfolioNewsEvent> processSources(
      List<PortfolioNewsCollection.Source> sources, long deadline) {
    if (!enabled) return List.of();
    var completed = new ArrayList<PortfolioNewsEvent>();
    String version = extractor.version();
    for (var source : sources.stream().limit(maxSources).toList()) {
      if (Thread.currentThread().isInterrupted()
          || deadline - System.nanoTime() < Duration.ofSeconds(30).toNanos()) break;
      var claim = repository.claim(source.key(), version, clock.instant(), dailyLimit);
      if (claim.isEmpty()) continue;
      String previous = MDC.get("eventExtractionId");
      MDC.put("eventExtractionId", claim.get().toString());
      try {
        List<PortfolioNewsEvent> events;
        try {
          events =
              extractor.extract(
                  source, clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate());
        } catch (RuntimeException failure) {
          repository.fail(
              claim.get(),
              failure instanceof PortfolioNewsEventExtractor.ExtractionFailure invalid
                  ? invalid.reason()
                  : failure instanceof BusinessException
                      ? "INVALID_EVENT_RESPONSE"
                      : "EXTRACTION_FAILED",
              clock.instant());
          log.atWarn()
              .addKeyValue("event", "portfolio.news.events.failed")
              .addKeyValue("errorType", failure.getClass().getSimpleName())
              .log("포트폴리오 사건 추출 실패");
          continue;
        }
        boolean saved = repository.complete(claim.get(), source, version, events, clock.instant());
        if (saved) completed.addAll(events);
        log.atInfo()
            .addKeyValue("event", "portfolio.news.events.completed")
            .addKeyValue("outcome", saved ? (events.isEmpty() ? "EMPTY" : "SUCCESS") : "DISCARDED")
            .addKeyValue("eventCount", saved ? events.size() : 0)
            .log("포트폴리오 사건 추출 종료");
      } catch (RuntimeException failure) {
        try {
          repository.fail(claim.get(), "EVENT_PROCESSING_FAILED", clock.instant());
        } catch (RuntimeException recordingFailure) {
          log.warn("사건 처리 실패 기록 불가: errorType={}", recordingFailure.getClass().getSimpleName());
        }
        log.warn("원문 단위 사건 처리 실패: errorType={}", failure.getClass().getSimpleName());
      } finally {
        if (previous == null) MDC.remove("eventExtractionId");
        else MDC.put("eventExtractionId", previous);
      }
    }
    return List.copyOf(completed);
  }
}
