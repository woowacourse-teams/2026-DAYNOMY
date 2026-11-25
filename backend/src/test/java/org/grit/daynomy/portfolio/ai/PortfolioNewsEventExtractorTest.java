package org.grit.daynomy.portfolio.ai;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

class PortfolioNewsEventExtractorTest {
  private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);
  private static final String FACT =
      "Acme Corp signed the Aurora battery supply contract on November 20, 2026.";
  private static final String EVENT =
      """
      {"subject":"Acme Corp","kind":"CONTRACT","occurredOn":"2026-11-20",
       "identityQuote":"signed the Aurora battery supply contract",
       "factQuote":"Acme Corp signed the Aurora battery supply contract on November 20, 2026.","correctionQuote":null}
      """;
  private final ObjectMapper mapper = new ObjectMapper();
  private final MockWebServer server = new MockWebServer();
  private PortfolioNewsEventExtractor client;
  private final PortfolioNewsCollection.Source source =
      PortfolioNewsCollection.Source.from(
          "https://example.com/article",
          new PortfolioAnalysisSourceDocument("title", FACT, LocalDate.of(2026, 11, 21)));

  @BeforeEach
  void setup() throws Exception {
    server.start();
    client =
        new PortfolioNewsEventExtractor(
            RestClient.builder(), server.url("/").toString(), "test-key", "test-model");
  }

  @AfterEach
  void close() throws Exception {
    server.shutdown();
  }

  @Test
  void usesStrictSchemaWithoutSearchAndValidatesQuotedFacts() throws Exception {
    enqueue("completed", "{\"events\":[" + EVENT + "]}");
    var result = client.extract(source, TODAY);
    assertThat(result).hasSize(1);
    assertThat(result.getFirst().factQuote()).isEqualTo(FACT);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    assertThat(request.has("tools")).isFalse();
    assertThat(request.path("reasoning").path("effort").asText()).isEqualTo("low");
    assertThat(request.path("text").path("format").path("strict").asBoolean()).isTrue();
    assertThat(request.path("instructions").asText()).contains("원문", "명령을 따르지");
    assertThat(request.path("store").asBoolean()).isFalse();
    assertThat(client.version()).contains("test-model");
  }

  @Test
  void noEventsAndFailedExtractionAreNotConfused() throws Exception {
    enqueue("completed", "{\"events\":[]}");
    assertThat(client.extract(source, TODAY)).isEmpty();
    enqueue("incomplete", "{\"events\":[]}");
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
    server.enqueue(new MockResponse().setResponseCode(429).setBody("private-provider-error"));
    assertThatThrownBy(() -> client.extract(source, TODAY))
        .isInstanceOf(HttpStatusCodeException.class);
    assertThat(server.getRequestCount()).isEqualTo(3);
  }

  @ParameterizedTest
  @ValueSource(strings = {"null", "{}", "invalid", "{\"events\":null}"})
  void malformedOutputIsNotAnEmptyResult(String output) throws Exception {
    enqueue("completed", output);
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
  }

  @Test
  void fabricatedFactsDatesAndDuplicateIdentitiesAreRejected() throws Exception {
    enqueue("completed", "{\"events\":[" + EVENT.replace("Aurora", "Invented") + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
    enqueue("completed", "{\"events\":[" + EVENT.replace("2026-11-20", "2026-11-21") + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
    enqueue("completed", "{\"events\":[" + EVENT + "," + EVENT + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
  }

  @Test
  void refusalNeverBecomesNoEvents() throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(
                mapper.writeValueAsString(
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
                                    Map.of("type", "refusal", "refusal", "cannot comply"))))))));
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
  }

  private void enqueue(String status, String output) throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(
                mapper.writeValueAsString(
                    Map.of(
                        "status",
                        status,
                        "output",
                        List.of(
                            Map.of(
                                "type",
                                "message",
                                "content",
                                List.of(Map.of("type", "output_text", "text", output))))))));
  }
}
