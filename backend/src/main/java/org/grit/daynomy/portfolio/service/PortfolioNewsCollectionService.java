package org.grit.daynomy.portfolio.service;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisDocumentClient;
import org.grit.daynomy.portfolio.ai.PortfolioNewsSearchClient;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.grit.daynomy.portfolio.repository.PortfolioNewsCollectionRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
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
      collect(target, deadline);
    }
  }

  public PortfolioNewsCollection collect(PortfolioNewsTarget target) {
    return collect(target, System.nanoTime() + settings.maxDuration().toNanos());
  }

  public PortfolioNewsCollection collect(PortfolioNewsTarget target, long deadline) {
    if (!hasTime(deadline)) return PortfolioNewsCollection.failed("COLLECTION_TIME_EXHAUSTED");
    var claim = repository.claim(target.key(), clock.instant(), settings.dailyLimit());
    if (claim.isEmpty()) return PortfolioNewsCollection.failed("COLLECTION_NOT_RESERVED");
    long started = System.nanoTime();
    PortfolioNewsCollection result;
    List<String> urls = List.of();
    List<String> previousUrls = List.of();
    boolean evidenceRecovery = target.key().startsWith("evidence:asset:");
    PortfolioNewsSearchClient.CandidatesRejected rejectedCandidates = null;
    try {
      var today = clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
      if (evidenceRecovery) {
        previousUrls =
            repository.recentSourceUrls(
                target.key().substring("evidence:".length()),
                clock.instant().minus(settings.retention()));
      }
      urls =
          evidenceRecovery
              ? search.searchForEvidence(target, today, previousUrls)
              : search.search(target, today);
      result = collectSources(urls, today);
    } catch (PortfolioNewsSearchClient.CandidatesRejected failure) {
      rejectedCandidates = failure;
      result = PortfolioNewsCollection.failed("NO_USABLE_CANDIDATE");
    } catch (RuntimeException failure) {
      // 예외 본문·요청·원문은 기록하지 않는다. 중단도 뉴스 없음으로 처리하지 않는다.
      result = PortfolioNewsCollection.failed("COLLECTION_FAILED");
    }
    if (!complete(claim.get(), result, started))
      return PortfolioNewsCollection.failed("RESERVATION_EXPIRED");
    var readable = result.sources().stream().map(PortfolioNewsCollection.Source::url).toList();
    var unavailable = urls.stream().filter(url -> !readable.contains(url)).toList();
    boolean emptySearch = result.status() == PortfolioNewsCollection.Status.EMPTY;
    if ((unavailable.isEmpty() && rejectedCandidates == null && !emptySearch) || !hasTime(deadline))
      return result;
    try {
      var replacementClaim =
          repository.claim("recovery:" + target.key(), clock.instant(), settings.dailyLimit());
      if (replacementClaim.isEmpty()) return result;
      long recoveryStarted = System.nanoTime();
      PortfolioNewsCollection replacement;
      try {
        var today = clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
        var alternatives =
            (evidenceRecovery || emptySearch
                    ? search.searchForEvidence(
                        target,
                        today,
                        unavailable,
                        Stream.concat(previousUrls.stream(), urls.stream()).distinct().toList())
                    : rejectedCandidates == null
                        ? search.searchAlternative(target, today, unavailable, urls)
                        : search.searchRejectedCandidates(target, today, rejectedCandidates))
                .stream().limit(3 - result.sources().size()).toList();
        replacement = collectSources(alternatives, today);
      } catch (RuntimeException failure) {
        replacement = PortfolioNewsCollection.failed("RECOVERY_FAILED");
      }
      if (!complete(replacementClaim.get(), replacement, recoveryStarted)) return result;
      if (replacement.sources().isEmpty()) return result;
      // 최초 실패 기록은 남기고, 복구된 원문을 기존 성공 원문과 함께 후속 검증에 전달한다.
      return new PortfolioNewsCollection(
          PortfolioNewsCollection.Status.PARTIAL,
          result.candidateCount() + replacement.candidateCount(),
          Stream.concat(result.sources().stream(), replacement.sources().stream())
              .distinct()
              .toList(),
          result.failureReason());
    } catch (DataAccessException failure) {
      log.atWarn()
          .addKeyValue("event", "portfolio.news.collection.recovery.failed")
          .addKeyValue("errorType", failure.getClass().getSimpleName())
          .log("추가 원문 복구 저장 실패, 최초 수집 결과 유지");
      return result;
    }
  }

  private PortfolioNewsCollection collectSources(List<String> urls, java.time.LocalDate today) {
    if (urls.isEmpty()) return PortfolioNewsCollection.collected(urls, Map.of());
    var fetched = documents.fetchAll(urls);
    var accepted =
        new java.util.LinkedHashMap<
            String,
            java.util.Optional<
                org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument>>();
    for (var url : urls) {
      var document = fetched.getOrDefault(url, java.util.Optional.empty());
      var recent =
          document.filter(
              d ->
                  d.publishedOn() != null
                      && !d.publishedOn().isBefore(today.minusDays(6))
                      && !d.publishedOn().isAfter(today));
      if (document.isPresent() && recent.isEmpty()) {
        log.atInfo()
            .addKeyValue("event", "portfolio.news.source.date.rejected")
            .addKeyValue(
                "reason",
                document.get().publishedOn() == null
                    ? "PUBLICATION_DATE_MISSING"
                    : "OUTSIDE_SEARCH_WINDOW")
            .log("최신 기사 발행일 검증 실패");
      }
      accepted.put(url, recent);
    }
    return PortfolioNewsCollection.collected(urls, accepted);
  }

  private boolean hasTime(long deadline) {
    return !Thread.currentThread().isInterrupted()
        && deadline - System.nanoTime() >= TARGET_BUDGET.toNanos();
  }

  private boolean complete(UUID runId, PortfolioNewsCollection result, long started) {
    boolean saved = repository.complete(runId, result, clock.instant());
    log.atInfo()
        .addKeyValue("event", "portfolio.news.collection.completed")
        .addKeyValue("runId", runId)
        .addKeyValue("outcome", saved ? result.status().name() : "DISCARDED")
        .addKeyValue("candidateCount", result.candidateCount())
        .addKeyValue("collectedCount", saved ? result.sources().size() : 0)
        .addKeyValue("failureReason", result.failureReason())
        .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        .log("포트폴리오 뉴스 원문 수집 종료");
    return saved;
  }
}
