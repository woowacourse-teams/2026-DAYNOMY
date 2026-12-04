package org.grit.daynomy.portfolio.ai;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.*;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.portfolio.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.web.client.RestClient;

class OpenAiPortfolioGroundedAnalysisTest {
  private final MockWebServer server = new MockWebServer();
  private final ObjectMapper mapper = new ObjectMapper();
  private final PortfolioAnalysisDocumentClient documents =
      mock(PortfolioAnalysisDocumentClient.class);
  private OpenAiPortfolioAnalysisClient client;

  @BeforeEach
  void setup() throws Exception {
    server.start();
    client =
        new OpenAiPortfolioAnalysisClient(
            RestClient.builder(),
            server.url("/").toString(),
            "test-key",
            "test-model",
            "test-search",
            5,
            new PortfolioAnalysisEvidenceVerifier(documents));
  }

  @AfterEach
  void close() throws Exception {
    server.shutdown();
  }

  @Test
  void analyzesStoredQuotesAndPriceWithoutSearchOrRefetchAndRetainsMissingAsset() throws Exception {
    enqueue(1);
    var result = client.analyze(List.of(target("Acme", true), target("Missing", false)));
    assertThat(result.impacts()).hasSize(2);
    assertThat(result.impacts().getFirst().direction()).isNotNull();
    assertThat(result.impacts().getFirst().sources().getFirst().factQuote())
        .isEqualTo("Acme revenue increased.");
    assertThat(result.impacts().get(1).direction()).isNull();
    assertThat(result.impacts().get(1).noNewNews()).isFalse();
    assertThat(server.getRequestCount()).isEqualTo(1);
    verifyNoInteractions(documents);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    assertThat(request.has("tools")).isFalse();
    assertThat(request.toString())
        .contains("가격 관측값과 기간별 등락 설명은 서버가 직접 구성", "STORED_EVENTS_NOT_SENTIMENT_CLASSIFIED");
    var supported =
        request
            .path("text")
            .path("format")
            .path("schema")
            .path("properties")
            .path("impacts")
            .path("items")
            .path("anyOf")
            .get(0);
    assertThat(supported.path("properties").has("expectedReaction")).isFalse();
    assertThat(supported.path("required").toString()).doesNotContain("expectedReaction");
    assertThat(result.impacts().getFirst().expectedReaction())
        .contains("10% 하락", "USD", "종가", "대비");
    assertThat(request.toString()).doesNotContain("quantity", "memberId", "purchasePrice");
  }

  @Test
  void missingStoredEvidenceDoesNotClaimNoNewNewsOrMakeAnAiCall() {
    var result = client.refresh(List.of(target("Acme", false)), "[]");
    assertThat(result.impacts().getFirst().direction()).isNull();
    assertThat(result.impacts().getFirst().noNewNews()).isFalse();
    assertThat(server.getRequestCount()).isZero();
    verifyNoInteractions(documents);
  }

  @Test
  void fabricatedReferenceCannotBypassExistingEvidenceValidation() throws Exception {
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            try {
              return response(999);
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
        });
    assertThatThrownBy(() -> client.analyze(List.of(target("Acme", true))))
        .isInstanceOf(BusinessException.class);
    assertThat(server.getRequestCount()).isLessThanOrEqualTo(2);
    verifyNoInteractions(documents);
  }

  @Test
  void fallingPriceRemainsExplicitEvenIfAiAddsAnOppositePriceClaim() throws Exception {
    server.enqueue(response(1, false, "현재 주가는 20% 상승했어요."));
    var result = client.analyze(List.of(target("Acme", true))).impacts().getFirst();
    assertThat(result.direction())
        .isEqualTo(org.grit.daynomy.market.domain.asset.ImpactDirection.POSITIVE);
    assertThat(result.expectedReaction())
        .contains("10% 하락", "사업 영향 판단과는 구분")
        .doesNotContain("20%", "상승했어요");
    assertThat(server.getRequestCount()).isEqualTo(1);
  }

  @Test
  void negativeBusinessImpactCanCoexistWithObservedPriceIncreaseOnRefresh() throws Exception {
    var original = target("Acme", true, true);
    var today = original.context().asOfDate();
    var price =
        new PortfolioAnalysisPriceContext(
            PortfolioAnalysisPriceContext.Status.AVAILABLE,
            "USD",
            "CLOSE",
            today,
            null,
            new BigDecimal("110"),
            today.minusDays(30),
            new BigDecimal("100"),
            new BigDecimal("10"),
            20);
    var input = withPrice(original, price);
    server.enqueue(response(1, true, null));
    var result = client.refresh(List.of(input), "[]").impacts().getFirst();
    assertThat(result.direction())
        .isEqualTo(org.grit.daynomy.market.domain.asset.ImpactDirection.NEGATIVE);
    assertThat(result.expectedReaction())
        .contains("10% 상승", today.minusDays(30).toString(), today.toString());
    assertThat(server.getRequestCount()).isEqualTo(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = PortfolioAnalysisPriceContext.Status.class,
      names = {
        "STALE_PRICE",
        "UNAVAILABLE",
        "INSUFFICIENT_HISTORY",
        "LOOKUP_FAILED",
        "AMBIGUOUS_ASSET"
      })
  void unavailablePriceNeverUsesAiPriceClaims(PortfolioAnalysisPriceContext.Status status)
      throws Exception {
    server.enqueue(response(1, false, "현재 주가는 상승 중이에요."));
    var input = withPrice(target("Acme", true), PortfolioAnalysisPriceContext.unavailable(status));
    var result = client.analyze(List.of(input)).impacts().getFirst();
    assertThat(result.direction()).isNotNull();
    assertThat(result.expectedReaction()).contains("판단할 수 없어요").doesNotContain("상승", "하락", "%");
    assertThat(server.getRequestCount()).isEqualTo(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"Acme", "가나다전자", "Beta Industries"})
  void recoversUnselectedStoredEvidenceOnceAndKeepsEventContext(String name) throws Exception {
    server.enqueue(storedResponse(storedImpact(name, null)));
    server.enqueue(storedResponse(storedImpact(name, 1)));

    var result = client.analyze(List.of(target(name, true))).impacts().getFirst();

    assertThat(result.direction()).isNotNull();
    assertThat(result.sources().getFirst().factQuote()).isEqualTo(name + " revenue increased.");
    assertThat(server.getRequestCount()).isEqualTo(2);
    server.takeRequest(1, TimeUnit.SECONDS);
    var correction = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    assertThat(correction.has("tools")).isFalse();
    var contexts = new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
    for (var message : correction.path("input")) {
      if (!message.path("role").asText().equals("user")) continue;
      var content = mapper.readTree(message.path("content").asText());
      if (content.has("analysisContexts")) contexts.add(content.path("analysisContexts"));
    }
    assertThat(contexts).hasSize(1);
    assertThat(contexts.getFirst().get(0).path("assetName").asText()).isEqualTo(name);
    assertThat(contexts.getFirst().get(0).path("context").path("direct").path("events")).hasSize(1);
    verifyNoInteractions(documents);
  }

  @Test
  void unresolvedStoredEvidenceStopsAfterOneCorrectionWithoutInventingNeutral() throws Exception {
    server.enqueue(storedResponse(storedImpact("Acme", null)));
    server.enqueue(storedResponse(storedImpact("Acme", null)));

    var result = client.refresh(List.of(target("Acme", true)), "[]").impacts().getFirst();

    assertThat(result.direction()).isNull();
    assertThat(result.sources()).isEmpty();
    assertThat(result.noNewNews()).isFalse();
    assertThat(server.getRequestCount()).isEqualTo(2);
    verifyNoInteractions(documents);
  }

  @Test
  void correctsOnlyUnselectedAssetAndRetainsSuccessfulAsset() throws Exception {
    server.enqueue(storedResponse(storedImpact("Acme", 1), storedImpact("Beta", null)));
    server.enqueue(storedResponse(storedImpact("Beta", 2)));

    var result = client.analyze(List.of(target("Acme", true), target("Beta", true)));

    assertThat(result.impacts())
        .hasSize(2)
        .allSatisfy(impact -> assertThat(impact.direction()).isNotNull());
    assertThat(
            result.impacts().stream()
                .filter(i -> i.assetName().equals("Acme"))
                .findFirst()
                .orElseThrow()
                .sources()
                .getFirst()
                .factQuote())
        .isEqualTo("Acme revenue increased.");
    assertThat(server.getRequestCount()).isEqualTo(2);
    server.takeRequest(1, TimeUnit.SECONDS);
    var correction = server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8();
    assertThat(correction).contains("Beta").doesNotContain("Acme");
    verifyNoInteractions(documents);
  }

  @Test
  void failedCorrectionPreservesOtherSuccessfulAssets() throws Exception {
    server.enqueue(storedResponse(storedImpact("Acme", 1), storedImpact("Beta", null)));
    server.enqueue(new MockResponse().setResponseCode(503));

    var result = client.analyze(List.of(target("Acme", true), target("Beta", true)));

    assertThat(
            result.impacts().stream()
                .filter(i -> i.assetName().equals("Acme"))
                .findFirst()
                .orElseThrow()
                .direction())
        .isNotNull();
    assertThat(
            result.impacts().stream()
                .filter(i -> i.assetName().equals("Beta"))
                .findFirst()
                .orElseThrow()
                .direction())
        .isNull();
    assertThat(server.getRequestCount()).isEqualTo(2);
    verifyNoInteractions(documents);
  }

  @Test
  void recoveredModelAnswerStillRequiresValidReference() throws Exception {
    server.enqueue(storedResponse(storedImpact("Acme", null)));
    server.enqueue(storedResponse(storedImpact("Acme", 999)));

    var result = client.analyze(List.of(target("Acme", true))).impacts().getFirst();
    assertThat(result.direction()).isNull();
    assertThat(result.sources()).isEmpty();
    assertThat(server.getRequestCount()).isEqualTo(2);
    verifyNoInteractions(documents);
  }

  private Map<String, Object> storedImpact(String name, Integer reference) {
    var impact = new LinkedHashMap<String, Object>();
    impact.put("assetName", name);
    impact.put("direction", reference == null ? null : "POSITIVE");
    impact.put("impactLevel", reference == null ? null : "MEDIUM");
    impact.put("issueSummary", reference == null ? "근거를 확인하지 못했어요." : "매출이 증가했어요.");
    impact.put("reason", reference == null ? "근거를 확인하지 못했어요." : "매출이 늘어 사업에 유리해요.");
    impact.put("outlook", reference == null ? "" : "다음 매출 발표를 확인해야 해요.");
    var proof = new LinkedHashMap<String, Object>();
    proof.put("reference", reference);
    proof.put("occurredOn", null);
    impact.put("evidence", reference == null ? List.of() : List.of(proof));
    return impact;
  }

  @SafeVarargs
  private final MockResponse storedResponse(Map<String, Object>... impacts) throws Exception {
    var text = mapper.writeValueAsString(Map.of("impacts", Arrays.asList(impacts)));
    var body =
        Map.of(
            "status",
            "completed",
            "output",
            List.of(
                Map.of(
                    "type",
                    "message",
                    "content",
                    List.of(
                        Map.of("type", "output_text", "text", text, "annotations", List.of())))));
    return new MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(mapper.writeValueAsString(body));
  }

  private PortfolioAnalysisTarget withPrice(
      PortfolioAnalysisTarget target, PortfolioAnalysisPriceContext price) {
    var old = target.context();
    return new PortfolioAnalysisTarget(
        target.assetName(),
        new PortfolioGroundedAnalysisInput(
            old.assetId(), old.identityStatus(), old.asOfDate(), old.direct(), old.macro(), price));
  }

  private PortfolioAnalysisTarget target(String name, boolean hasEvidence) {
    return target(name, hasEvidence, false);
  }

  private PortfolioAnalysisTarget target(String name, boolean hasEvidence, boolean negative) {
    var today = LocalDate.now(ZoneId.of("Asia/Seoul"));
    var source =
        new PortfolioNewsEvidence.Source(
            "source-" + name,
            "https://example.com/earnings-" + name.replace(" ", "-"),
            name + " earnings",
            today,
            name + (negative ? " revenue decreased." : " revenue increased."),
            null,
            PortfolioNewsEvent.Change.INITIAL,
            null,
            Instant.now(),
            false,
            PortfolioNewsEvidence.DateBasis.PUBLICATION);
    var event =
        new PortfolioNewsEvidence.Event(
            "event", name, PortfolioNewsEvent.Kind.EARNINGS, null, today, List.of(source));
    var group =
        new PortfolioNewsEvidence.Group(hasEvidence ? List.of(event) : List.of(), false, false);
    var empty = new PortfolioNewsEvidence.Group(List.of(), false, false);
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
        name, new PortfolioGroundedAnalysisInput(1L, "NAME", today, group, empty, price));
  }

  private void enqueue(int reference) throws Exception {
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            try {
              return response(reference);
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
          }
        });
  }

  private MockResponse response(int reference) throws Exception {
    return response(reference, false, null);
  }

  private MockResponse response(int reference, boolean negative, String aiReaction)
      throws Exception {
    var impact = new LinkedHashMap<String, Object>();
    impact.put("assetName", "Acme");
    impact.put("direction", negative ? "NEGATIVE" : "POSITIVE");
    impact.put("impactLevel", "MEDIUM");
    impact.put("issueSummary", negative ? "매출이 감소했어요." : "매출이 증가했어요.");
    if (aiReaction != null) impact.put("expectedReaction", aiReaction);
    impact.put("outlook", "다음 매출 발표를 확인해야 해요.");
    impact.put("reason", negative ? "매출이 줄어 사업에 불리해요." : "매출이 늘어 사업에 유리해요.");
    var proof = new LinkedHashMap<String, Object>();
    proof.put("reference", reference);
    proof.put("occurredOn", null);
    impact.put("evidence", List.of(proof));
    var json = mapper.writeValueAsString(Map.of("impacts", List.of(impact)));
    var body =
        Map.of(
            "status",
            "completed",
            "output",
            List.of(
                Map.of(
                    "type",
                    "message",
                    "content",
                    List.of(
                        Map.of("type", "output_text", "text", json, "annotations", List.of())))));
    return new MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(mapper.writeValueAsString(body));
  }
}
