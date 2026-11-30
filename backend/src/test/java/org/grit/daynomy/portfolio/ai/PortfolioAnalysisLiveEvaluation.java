package org.grit.daynomy.portfolio.ai;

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
import org.grit.daynomy.portfolio.domain.*;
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
              var urls =
                  search.search(
                      new PortfolioNewsTarget(
                          "asset:" + asset.id(), asset.name() + " / " + name + " 주요 사건 및 정정"),
                      today);
              var collected = PortfolioNewsCollection.collected(urls, documents.fetchAll(urls));
              var extractionFailures = new ArrayList<String>();
              for (var source : collected.sources().stream().limit(2).toList()) {
                try {
                  for (var event : extractor.extract(source, today)) {
                    var match = PortfolioAssetIdentity.match(event.subject(), assets);
                    if (match.assetId() == null && event.kind() != PortfolioNewsEvent.Kind.MACRO)
                      continue;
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
                    candidates.add(
                        new PortfolioNewsEvidence.Candidate(
                            match.assetId(),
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
                }
              }
              return Map.of(
                  "candidateUrls",
                  urls,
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
      writeReport();
      logger.detachAppender(usage);
      usage.stop();
      documents.close();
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
                "Live AI and document clients; no DB, scheduler, shared cache or recovery orchestration. New preparation separately measured. Live price unavailable; controlled price is synthetic. Two trials per live path; no p95 or causal quality score.",
                "measurements",
                measurements));
  }
}
