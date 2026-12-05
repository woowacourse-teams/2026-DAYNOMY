package org.grit.daynomy.portfolio.ai;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.PortfolioNewsCollectionRepository;
import org.grit.daynomy.portfolio.service.PortfolioNewsCollectionService;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

/** 수동 실행 전용. 실제 API 비용이 발생하며 운영 DB·회원 정보는 사용하지 않는다. */
public final class PortfolioAnalysisLiveEvaluation {
  private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
  private final ListAppender<ILoggingEvent> usage = new ListAppender<>();
  private final List<Map<String, Object>> measurements = new ArrayList<>();
  private final Path output;
  private final String model;
  private final String searchModel;
  private final PortfolioAnalysisDocumentClient documents;
  private final OpenAiPortfolioAnalysisClient client;
  private final PortfolioNewsSearchClient search;
  private final PortfolioNewsEventExtractor extractor;
  private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));

  private PortfolioAnalysisLiveEvaluation(Path output, String key) {
    this.output = output;
    this.model = System.getenv().getOrDefault("PORTFOLIO_ANALYSIS_MODEL", "gpt-5.4-mini");
    this.searchModel = System.getenv().getOrDefault("PORTFOLIO_SOURCE_SEARCH_MODEL", model);
    var calls = new AtomicInteger();
    var builder =
        RestClient.builder()
            .requestInterceptor(
                (request, body, execution) -> {
                  if (calls.incrementAndGet() > 40)
                    throw new IllegalStateException("EVALUATION_CALL_BUDGET_EXCEEDED");
                  return execution.execute(request, body);
                });
    documents = new PortfolioAnalysisDocumentClient();
    client =
        new OpenAiPortfolioAnalysisClient(
            builder,
            "https://api.openai.com/v1",
            key,
            model,
            searchModel,
            1,
            new PortfolioAnalysisEvidenceVerifier(documents));
    search = new PortfolioNewsSearchClient(builder, "https://api.openai.com/v1", key, searchModel);
    extractor = new PortfolioNewsEventExtractor(builder, "https://api.openai.com/v1", key, model);
  }

  public static void main(String[] args) throws Exception {
    String key = System.getenv("OPENAI_API_KEY");
    if (key == null || key.isBlank())
      throw new IllegalArgumentException("OPENAI_API_KEY is required");
    if (args.length != 1) throw new IllegalArgumentException("Provide report JSON path");
    var evaluation = new PortfolioAnalysisLiveEvaluation(Path.of(args[0]), key);
    evaluation.run();
  }

  static Set<Long> matchedAssets(PortfolioNewsEvent event, List<PortfolioAssetIdentity> assets) {
    var matched = new LinkedHashSet<Long>();
    if (event.kind() == PortfolioNewsEvent.Kind.MACRO) matched.add(null);
    else {
      var actor = PortfolioAssetIdentity.match(event.subject(), assets);
      if (actor.assetId() != null) matched.add(actor.assetId());
    }
    for (var company : event.relatedCompanies()) {
      var related = PortfolioAssetIdentity.match(company, assets);
      if (related.assetId() != null) matched.add(related.assetId());
    }
    return matched;
  }

  private void run() throws Exception {
    var logger = (Logger) LoggerFactory.getLogger(PortfolioAnalysisCall.class);
    usage.start();
    logger.addAppender(usage);
    try {
      var assets =
          List.of(
              new PortfolioAssetIdentity(
                  1, "NVIDIA Corporation", "엔비디아", "NVDA", "NASDAQ", List.of("NVIDIA")),
              new PortfolioAssetIdentity(
                  2,
                  "Samsung Electronics",
                  "삼성전자",
                  "005930",
                  "KOSPI",
                  List.of("Samsung Electronics Co., Ltd.")));
      for (var asset : assets) {
        String name = asset.nameKo();
        measure(name, "legacy_1", () -> client.analyze(List.of(new PortfolioAnalysisTarget(name))));
        var candidates = new ArrayList<PortfolioNewsEvidence.Candidate>();
        measure(
            name,
            "new_preparation",
            () -> {
              var runs = new ArrayList<Map<String, Object>>();
              var repository = mock(PortfolioNewsCollectionRepository.class);
              var keys = new HashMap<UUID, String>();
              when(repository.claim(anyString(), any(), anyInt()))
                  .thenAnswer(
                      invocation -> {
                        var id = UUID.randomUUID();
                        keys.put(id, invocation.getArgument(0));
                        return Optional.of(id);
                      });
              doAnswer(
                      invocation -> {
                        PortfolioNewsCollection result = invocation.getArgument(1);
                        runs.add(
                            Map.of(
                                "target", keys.get(invocation.getArgument(0)),
                                "status", result.status().name(),
                                "candidateCount", result.candidateCount(),
                                "readableSources", result.sources().size(),
                                "failureReason", Objects.toString(result.failureReason(), "")));
                        return true;
                      })
                  .when(repository)
                  .complete(any(), any(), any());
              var collection =
                  new PortfolioNewsCollectionService(
                      search,
                      documents,
                      repository,
                      new PortfolioNewsCollectionSettings(
                          6, 18, Duration.ofMinutes(2), Duration.ofDays(7)));
              var collected =
                  collection.collect(
                      new PortfolioNewsTarget(
                          "asset:" + asset.id(),
                          asset.name()
                              + " / "
                              + name
                              + " ("
                              + asset.code()
                              + ", "
                              + asset.market()
                              + ") 기업 주요 뉴스"));
              var extractionFailures = new ArrayList<String>();
              var sourceStages = new ArrayList<Map<String, Object>>();
              for (var source : collected.sources().stream().limit(2).toList()) {
                var stage = new LinkedHashMap<String, Object>();
                stage.put("url", source.url());
                stage.put("bodyCharacters", source.body().length());
                stage.put("publishedOn", Objects.toString(source.publishedOn(), "UNKNOWN"));
                stage.put("bodyTruncated", source.bodyTruncated());
                var identities = new ArrayList<Map<String, Object>>();
                stage.put("identities", identities);
                sourceStages.add(stage);
                try {
                  var events = extractor.extract(source, today);
                  stage.put("extractedEvents", events.size());
                  stage.put("outcome", events.isEmpty() ? "NO_EXTRACTED_EVENT" : "EXTRACTED");
                  for (var event : events) {
                    var match = PortfolioAssetIdentity.match(event.subject(), assets);
                    identities.add(
                        Map.of(
                            "subject", event.subject(),
                            "kind", event.kind().name(),
                            "identityStatus", match.kind(),
                            "assetId", Objects.toString(match.assetId(), "UNMATCHED"),
                            "occurredOn", Objects.toString(event.occurredOn(), "UNKNOWN")));
                    var matchedAssets = matchedAssets(event, assets);
                    if (matchedAssets.isEmpty()) continue;
                    var proof =
                        new PortfolioNewsEvidence.Source(
                            source.key(),
                            source.url(),
                            source.title(),
                            source.publishedOn(),
                            event.factQuote(),
                            event.correctionQuote(),
                            event.change(null, false),
                            null,
                            Instant.now(),
                            source.bodyTruncated(),
                            PortfolioNewsEvidence.DateBasis.PUBLICATION);
                    for (Long matchedAsset : matchedAssets)
                      candidates.add(
                          new PortfolioNewsEvidence.Candidate(
                              matchedAsset,
                              event.key(),
                              event.subject(),
                              event.kind(),
                              event.occurredOn(),
                              proof,
                              false,
                              false));
                  }
                } catch (RuntimeException failure) {
                  extractionFailures.add(failure.getClass().getSimpleName());
                  stage.put("outcome", "EXTRACTION_FAILED");
                  stage.put("errorType", failure.getClass().getSimpleName());
                  if (failure instanceof PortfolioNewsEventExtractor.ExtractionFailure invalid)
                    stage.put("reason", invalid.reason());
                }
              }
              var selection = PortfolioNewsEvidence.select(List.of(asset.id()), candidates, today);
              var selectedGroup = selection.assets().get(asset.id());
              return Map.of(
                  "sourceStages",
                  sourceStages,
                  "selectedDirectEvents",
                  selectedGroup.events().size(),
                  "selectedMacroEvents",
                  selection.macro().events().size(),
                  "undatedSources",
                  selectedGroup.undatedSources(),
                  "collectionRuns",
                  runs,
                  "readableUrls",
                  collected.sources().stream().map(PortfolioNewsCollection.Source::url).toList(),
                  "readableSources",
                  collected.sources().size(),
                  "matchedEvents",
                  candidates.size(),
                  "extractionFailures",
                  extractionFailures);
            });
        var selected = PortfolioNewsEvidence.select(List.of(asset.id()), candidates, today);
        var target =
            new PortfolioAnalysisTarget(
                name,
                new PortfolioGroundedAnalysisInput(
                    asset.id(),
                    "NAME",
                    today,
                    selected.assets().get(asset.id()),
                    selected.macro(),
                    PortfolioAnalysisPriceContext.unavailable(
                        PortfolioAnalysisPriceContext.Status.UNAVAILABLE)));
        measure(name, "new_ready_1", () -> client.analyze(List.of(target)));
        // 순서 편향을 줄이되 표본 2회는 운영 p95를 추정하기에 충분하지 않다.
        measure(name, "new_ready_2", () -> client.analyze(List.of(target)));
        measure(name, "legacy_2", () -> client.analyze(List.of(new PortfolioAnalysisTarget(name))));
      }
      measure(
          "synthetic_positive_business_falling_price",
          "controlled_new",
          () -> client.analyze(List.of(controlled(false))));
      measure(
          "synthetic_correction",
          "controlled_new",
          () -> client.analyze(List.of(controlled(true))));
      var empty = new PortfolioNewsEvidence.Group(List.of(), false, false);
      var unknown =
          new PortfolioAnalysisTarget(
              "Unknown issuer",
              new PortfolioGroundedAnalysisInput(
                  null,
                  "UNMATCHED",
                  today,
                  empty,
                  empty,
                  PortfolioAnalysisPriceContext.unavailable(
                      PortfolioAnalysisPriceContext.Status.UNAVAILABLE)));
      measure(
          "synthetic_missing_evidence",
          "controlled_new",
          () -> client.refresh(List.of(unknown), "[]"));
    } finally {
      try {
        writeReport();
      } finally {
        try {
          logger.detachAppender(usage);
        } finally {
          try {
            usage.stop();
          } finally {
            documents.close();
          }
        }
      }
    }
  }

  private PortfolioAnalysisTarget controlled(boolean correction) {
    String fact =
        correction
            ? "Acme announced that its new supply contract was cancelled."
            : "Acme reported higher revenue and improved operating profitability.";
    String corrected =
        correction
            ? "Correction: Acme announced that its new supply contract was cancelled. The earlier report of a completed contract was incorrect."
            : null;
    var source =
        new PortfolioNewsEvidence.Source(
            "synthetic",
            "https://example.com/evaluation-article",
            "Synthetic evaluation fixture",
            today,
            fact,
            corrected,
            correction ? PortfolioNewsEvent.Change.CORRECTION : PortfolioNewsEvent.Change.INITIAL,
            correction ? "old" : null,
            Instant.now(),
            false,
            PortfolioNewsEvidence.DateBasis.PUBLICATION);
    var event =
        new PortfolioNewsEvidence.Event(
            "synthetic-event",
            "Acme",
            PortfolioNewsEvent.Kind.CONTRACT,
            null,
            today,
            List.of(source));
    var group = new PortfolioNewsEvidence.Group(List.of(event), false, false);
    var price =
        new PortfolioAnalysisPriceContext(
            PortfolioAnalysisPriceContext.Status.AVAILABLE,
            "USD",
            "CLOSE",
            today,
            null,
            new BigDecimal("90"),
            today.minusDays(30),
            new BigDecimal("100"),
            new BigDecimal("-10"),
            20);
    return new PortfolioAnalysisTarget(
        "Acme",
        new PortfolioGroundedAnalysisInput(
            99L,
            "NAME",
            today,
            group,
            new PortfolioNewsEvidence.Group(List.of(), false, false),
            price));
  }

  private void measure(String scenario, String phase, java.util.function.Supplier<?> action)
      throws Exception {
    usage.list.clear();
    long start = System.nanoTime();
    var row = new LinkedHashMap<String, Object>();
    row.put("scenario", scenario);
    row.put("phase", phase);
    row.put("startedAt", Instant.now().toString());
    try {
      Object result = action.get();
      row.put("result", result);
      row.put("outcome", classify(result));
    } catch (RuntimeException failure) {
      row.put("outcome", "FAILED");
      row.put("errorType", failure.getClass().getSimpleName());
    }
    row.put("elapsedMs", (System.nanoTime() - start) / 1_000_000);
    var calls = new ArrayList<Map<String, Object>>();
    for (var event : List.copyOf(usage.list)) {
      var values = new LinkedHashMap<String, Object>();
      if (event.getKeyValuePairs() != null)
        for (var pair : event.getKeyValuePairs()) values.put(pair.key, pair.value);
      calls.add(values);
    }
    row.put("calls", calls);
    measurements.add(row);
    writeReport();
    System.out.println(
        "EVALUATION "
            + scenario
            + " "
            + phase
            + " "
            + row.get("outcome")
            + " "
            + row.get("elapsedMs")
            + "ms");
  }

  // 판단 보류와 일부 성공을 분석 성공률·지연 개선으로 잘못 집계하지 않는다.
  static String classify(Object result) {
    if (result instanceof PortfolioAnalysisResult analysis) {
      long supported =
          analysis.impacts().stream()
              .filter(
                  i -> i.direction() != null && i.impactLevel() != null && !i.sources().isEmpty())
              .count();
      if (supported == 0) return "INSUFFICIENT_EVIDENCE";
      return supported == analysis.impacts().size()
          ? "ANALYZED_REQUIRES_REVIEW"
          : "PARTIAL_REQUIRES_REVIEW";
    }
    if (result instanceof Map<?, ?> preparation
        && preparation.get("selectedDirectEvents") instanceof Number selected)
      return selected.intValue() > 0 ? "PREPARED_REQUIRES_REVIEW" : "NO_SELECTED_EVIDENCE";
    if (result instanceof Map<?, ?> preparation
        && preparation.get("matchedEvents") instanceof Number count)
      return count.intValue() > 0 ? "PREPARED_REQUIRES_REVIEW" : "NO_MATCHED_EVIDENCE";
    throw new IllegalArgumentException("Unsupported evaluation result");
  }

  private void writeReport() throws Exception {
    Files.createDirectories(output.toAbsolutePath().getParent());
    JSON.writerWithDefaultPrettyPrinter()
        .writeValue(
            output.toFile(),
            Map.of(
                "model",
                model,
                "searchModel",
                searchModel,
                "asOf",
                today.toString(),
                "scope",
                "Live AI/document clients and collection recovery service; mocked repository always grants reservations. No DB, scheduler, shared cache, alias recovery or request recovery orchestration. New preparation separately measured. Live price unavailable; controlled price is synthetic. Two trials per live path; no p95 or causal quality score.",
                "measurements",
                measurements));
  }
}
