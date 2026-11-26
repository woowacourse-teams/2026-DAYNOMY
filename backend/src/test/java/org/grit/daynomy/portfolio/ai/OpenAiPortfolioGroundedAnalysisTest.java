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
        .contains(
            "comparisonDate", "-10", "실시간 수익률이 아닙니다", "STORED_EVENTS_NOT_SENTIMENT_CLASSIFIED");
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

  private PortfolioAnalysisTarget target(String name, boolean hasEvidence) {
    var today = LocalDate.now(ZoneId.of("Asia/Seoul"));
    var source =
        new PortfolioNewsEvidence.Source(
            "source",
            "https://example.com/earnings-2026",
            "Acme earnings",
            today,
            "Acme revenue increased.",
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
    var impact = new LinkedHashMap<String, Object>();
    impact.put("assetName", "Acme");
    impact.put("direction", "POSITIVE");
    impact.put("impactLevel", "MEDIUM");
    impact.put("issueSummary", "매출이 증가했어요.");
    impact.put("expectedReaction", "매출 증가는 유리하지만 관측 기간의 가격은 하락했어요.");
    impact.put("outlook", "다음 매출 발표를 확인해야 해요.");
    impact.put("reason", "매출이 늘어 사업에 유리해요.");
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
