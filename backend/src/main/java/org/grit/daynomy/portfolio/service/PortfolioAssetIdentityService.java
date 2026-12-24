package org.grit.daynomy.portfolio.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisDocumentClient;
import org.grit.daynomy.portfolio.ai.PortfolioNewsSearchClient;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument;
import org.grit.daynomy.portfolio.domain.PortfolioAssetIdentity;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.grit.daynomy.portfolio.repository.PortfolioAssetIdentityRepository;
import org.grit.daynomy.portfolio.repository.PortfolioNewsCollectionRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class PortfolioAssetIdentityService {
  private final PortfolioAssetIdentityRepository identities;
  private final PortfolioNewsCollectionRepository collections;
  private final PortfolioNewsSearchClient search;
  private final PortfolioAnalysisDocumentClient documents;
  private final PortfolioNewsCollectionSettings settings;
  private final boolean enabled;
  private final Clock clock;

  @Autowired
  public PortfolioAssetIdentityService(
      PortfolioAssetIdentityRepository identities,
      PortfolioNewsCollectionRepository collections,
      PortfolioNewsSearchClient search,
      PortfolioAnalysisDocumentClient documents,
      PortfolioNewsCollectionSettings settings,
      @Value("${portfolio.analysis.events.enabled:${portfolio.analysis.collection.enabled:false}}")
          boolean enabled) {
    this(identities, collections, search, documents, settings, enabled, Clock.systemUTC());
  }

  PortfolioAssetIdentityService(
      PortfolioAssetIdentityRepository identities,
      PortfolioNewsCollectionRepository collections,
      PortfolioNewsSearchClient search,
      PortfolioAnalysisDocumentClient documents,
      PortfolioNewsCollectionSettings settings,
      boolean enabled,
      Clock clock) {
    this.identities = identities;
    this.collections = collections;
    this.search = search;
    this.documents = documents;
    this.settings = settings;
    this.enabled = enabled;
    this.clock = clock;
  }

  public void resolve() {
    if (!enabled) return;
    long deadline = System.nanoTime() + settings.maxDuration().toNanos();
    int calls = 0;
    var assets = identities.assets();
    for (var subject : identities.pending()) {
      if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) break;
      var match =
          !subject.relatedCompany() && subject.kind().equals("MACRO")
              ? new PortfolioAssetIdentity.Match(null, "MACRO")
              : PortfolioAssetIdentity.match(subject.subject(), assets);
      if (match.kind().equals("UNMATCHED") && calls < 2 && remaining(deadline)) {
        int used = recover(subject, assets, 2 - calls, deadline);
        calls += used;
        if (used > 0) {
          assets = identities.assets();
          match = PortfolioAssetIdentity.match(subject.subject(), assets);
        }
      }
      identities.record(subject, match, clock.instant());
      log.atInfo()
          .addKeyValue("event", "portfolio.identity.match.completed")
          .addKeyValue("eventKey", subject.eventKey())
          .addKeyValue("scope", subject.relatedCompany() ? "RELATED_COMPANY" : "ACTOR")
          .addKeyValue("sourceKey", subject.sourceKey())
          .addKeyValue("outcome", match.kind())
          .log("포트폴리오 사건 자산 연결 종료");
    }
  }

  private int recover(
      PortfolioAssetIdentityRepository.Subject subject,
      List<PortfolioAssetIdentity> assets,
      int budget,
      long deadline) {
    var candidateIds = identities.candidates(subject.eventKey());
    var candidates = assets.stream().filter(a -> candidateIds.contains(a.id())).toList();
    // 검색 대상만으로 동일 기업이라고 확정하지 않으며 후보가 여럿이면 추측하지 않는다.
    if (candidates.size() != 1) return 0;
    var candidate = candidates.getFirst();
    String key = "alias:" + hash(subject.subject());
    var claim = collections.claim(key, clock.instant(), settings.dailyLimit());
    if (claim.isEmpty()) return 0;
    boolean saved = verifyAlias(claim.get(), candidate, subject.subject(), key);
    if (!saved || budget < 2 || !remaining(deadline)) return 1;
    var match = PortfolioAssetIdentity.match(subject.subject(), identities.assets());
    if (match.assetId() == null) return 1;
    // 동일성 검증과 최신 뉴스 보완을 합쳐 실행당 2회, 일 6회 안에서만 수행한다.
    var newsClaim = collections.claim(key + ":news", clock.instant(), settings.dailyLimit());
    if (newsClaim.isEmpty()) return 1;
    collectNews(
        newsClaim.get(),
        new PortfolioNewsTarget(key + ":news", query(candidate, subject.subject()) + " 주요 뉴스"));
    return 2;
  }

  private boolean verifyAlias(
      UUID run, PortfolioAssetIdentity candidate, String alias, String key) {
    PortfolioNewsCollection result;
    var proofs = new LinkedHashMap<String, String>();
    try {
      var urls =
          search.searchIdentity(
              new PortfolioNewsTarget(key, query(candidate, alias) + " 회사 이름 대응 확인"), today());
      var fetched =
          urls.isEmpty()
              ? Map.<String, Optional<PortfolioAnalysisSourceDocument>>of()
              : documents.fetchAll(urls);
      for (var url : urls)
        fetched
            .getOrDefault(url, Optional.empty())
            .flatMap(doc -> candidate.evidence(alias, doc))
            .ifPresent(quote -> proofs.put(url, quote));
      result = PortfolioNewsCollection.collected(urls, fetched);
      if (proofs.isEmpty() && !result.sources().isEmpty())
        result =
            new PortfolioNewsCollection(
                result.status(), result.candidateCount(), result.sources(), "IDENTITY_UNVERIFIED");
    } catch (RuntimeException failure) {
      proofs.clear();
      result = PortfolioNewsCollection.failed("IDENTITY_SEARCH_FAILED");
    }
    collections.complete(run, result, clock.instant());
    boolean saved = false;
    for (var proof : proofs.entrySet()) {
      saved =
          identities.saveAlias(
              run, candidate, alias, proof.getKey(), proof.getValue(), clock.instant());
      if (saved) break;
    }
    log.atInfo()
        .addKeyValue("event", "portfolio.identity.lookup.completed")
        .addKeyValue("runId", run)
        .addKeyValue("outcome", saved ? "VERIFIED" : "UNVERIFIED")
        .addKeyValue("failureReason", result.failureReason())
        .log("포트폴리오 별칭 확인 종료");
    return saved;
  }

  private String query(PortfolioAssetIdentity asset, String alias) {
    return asset.name()
        + " / "
        + Objects.toString(asset.nameKo(), "")
        + " / "
        + alias
        + " ("
        + asset.market()
        + ": "
        + asset.code()
        + ")";
  }

  private void collectNews(UUID claim, PortfolioNewsTarget target) {
    PortfolioNewsCollection result;
    try {
      var date = today();
      var urls = search.search(target, date);
      Map<String, Optional<PortfolioAnalysisSourceDocument>> fetched =
          urls.isEmpty() ? Map.of() : documents.fetchAll(urls);
      var accepted = new LinkedHashMap<String, Optional<PortfolioAnalysisSourceDocument>>();
      for (var url : urls)
        accepted.put(
            url,
            fetched
                .getOrDefault(url, Optional.empty())
                .filter(
                    d ->
                        d.publishedOn() != null
                            && !d.publishedOn().isBefore(date.minusDays(6))
                            && !d.publishedOn().isAfter(date)));
      result = PortfolioNewsCollection.collected(urls, accepted);
    } catch (RuntimeException failure) {
      result = PortfolioNewsCollection.failed("COLLECTION_FAILED");
    }
    boolean saved = collections.complete(claim, result, clock.instant());
    log.atInfo()
        .addKeyValue("event", "portfolio.identity.news.completed")
        .addKeyValue("runId", claim)
        .addKeyValue("outcome", saved ? result.status().name() : "DISCARDED")
        .addKeyValue("failureReason", result.failureReason())
        .log("포트폴리오 별칭 뉴스 보완 종료");
  }

  private LocalDate today() {
    return clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
  }

  private boolean remaining(long deadline) {
    return deadline - System.nanoTime() > Duration.ofSeconds(30).toNanos();
  }

  private static String hash(String subject) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(
                      PortfolioAssetIdentity.normalize(subject)
                          .replace(" ", "")
                          .getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
