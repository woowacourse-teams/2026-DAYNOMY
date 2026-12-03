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
       "factReference":1,"correctionReference":null}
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

  @ParameterizedTest
  @ValueSource(strings = {"Acme Corp", "Contoso Ltd", "삼성전자"})
  void selectsAnOriginalSentenceWithoutCombiningNonAdjacentFacts(String subject) throws Exception {
    String first = subject + " reported higher revenue and improved profitability.";
    String second = "An unrelated statement separates the verified facts.";
    String third = subject + " signed the Aurora battery supply contract.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/report",
            new PortfolioAnalysisSourceDocument(
                "title", first + " " + second + " " + third, TODAY));
    assertThat(
            new PortfolioAnalysisSourceDocument("title", input.body(), TODAY)
                .rejectionReason(first + " " + third, TODAY, null, first + " " + third))
        .isEqualTo("QUOTE_NOT_IN_ARTICLE");
    var event =
        Map.of(
            "subject",
            subject,
            "kind",
            "CONTRACT",
            "identityQuote",
            "signed the Aurora battery supply contract",
            "factReference",
            3);
    var node = mapper.valueToTree(event);
    ((com.fasterxml.jackson.databind.node.ObjectNode) node)
        .putNull("occurredOn")
        .putNull("correctionReference");
    enqueue("completed", mapper.writeValueAsString(Map.of("events", List.of(node))));
    assertThat(client.extract(input, TODAY).getFirst().factQuote()).isEqualTo(third);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var quotes = mapper.readTree(request.path("input").asText()).path("quotes");
    assertThat(quotes.path("3").asText()).isEqualTo(third);
  }

  @ParameterizedTest
  @ValueSource(strings = {"Acme Co.", "Contoso Inc.", "Example Ltd.", "U.S. regulators"})
  void preservesSubjectAndEventAcrossAbbreviationsAndDatelines(String subject) throws Exception {
    String fact = "SEOUL, Nov. 20 -- " + subject + " signed the Aurora battery supply contract.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/report",
            new PortfolioAnalysisSourceDocument(
                "title", fact + " A separate statement follows.", TODAY));
    enqueue("completed", "{\"events\":[" + EVENT.replace("Acme Corp", subject) + "]}");

    assertThat(client.extract(input, TODAY).getFirst().factQuote()).isEqualTo(fact);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var quotes = mapper.readTree(request.path("input").asText()).path("quotes");
    assertThat(quotes.path("1").asText()).isEqualTo(fact);
    assertThat(quotes.path("2").asText()).isEqualTo("A separate statement follows.");
  }

  @Test
  void preservesContiguousContextForPronounsWithoutRewritingTheOriginal() throws Exception {
    String body =
        "Acme Corp announced its business update.  The company signed the Aurora battery supply contract.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/report",
            new PortfolioAnalysisSourceDocument("title", body, TODAY));
    enqueue(
        "completed",
        "{\"events\":[" + EVENT.replace("\"factReference\":1", "\"factReference\":3") + "]}");

    var event = client.extract(input, TODAY).getFirst();
    assertThat(event.subject()).isEqualTo("Acme Corp");
    assertThat(event.factQuote()).isEqualTo(body);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var quotes = mapper.readTree(request.path("input").asText()).path("quotes");
    assertThat(quotes.path("3").asText()).isEqualTo(body);
  }

  @Test
  void doesNotCreateContextAcrossParagraphs() throws Exception {
    String body =
        "Acme Corp announced its business update.\nThe company signed the Aurora battery supply contract.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/report",
            new PortfolioAnalysisSourceDocument("title", body, TODAY));
    enqueue("completed", "{\"events\":[]}");
    client.extract(input, TODAY);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var quotes = mapper.readTree(request.path("input").asText()).path("quotes");
    assertThat(quotes.size()).isEqualTo(2);
  }

  @Test
  void recoversInvalidIdentityQuoteFromVerifiedOriginalFactWithoutAcceptingWrongSubject()
      throws Exception {
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT.replace("signed the Aurora battery supply contract", "invented identifier")
            + "]}");
    var event = client.extract(source, TODAY).getFirst();
    assertThat(event.factQuote()).isEqualTo(FACT);
    assertThat(event.identityQuote()).isEqualTo(FACT);
    enqueue("completed", "{\"events\":[" + EVENT.replace("Acme Corp", "Unrelated issuer") + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY))
        .isInstanceOf(PortfolioNewsEventExtractor.ExtractionFailure.class);
  }

  @Test
  void verifiedCorrectionReferencesStillKeepTheCorrectionEvidence() throws Exception {
    String correction =
        "Correction: Acme Corp signed the Aurora battery supply contract was reported incorrectly.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/correction",
            new PortfolioAnalysisSourceDocument("title", FACT + " " + correction, TODAY));
    String corrected =
        EVENT
            .replace("\"occurredOn\":\"2026-11-20\"", "\"occurredOn\":null")
            .replace("\"factReference\":1", "\"factReference\":2")
            .replace("\"correctionReference\":null", "\"correctionReference\":2");
    enqueue("completed", "{\"events\":[" + corrected + "]}");
    var result = client.extract(input, TODAY).getFirst();
    assertThat(result.factQuote()).isEqualTo(correction);
    assertThat(result.correctionQuote()).isEqualTo(correction);
  }

  @Test
  void unverifiedWeekdayDateDoesNotDiscardAVerifiedFact() throws Exception {
    String fact = "Acme Corp on Tuesday signed the Aurora battery supply contract.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/report",
            new PortfolioAnalysisSourceDocument("title", fact, TODAY));
    enqueue("completed", "{\"events\":[" + EVENT + "]}");
    var event = client.extract(input, TODAY).getFirst();
    assertThat(event.occurredOn()).isNull();
    assertThat(event.factQuote()).isEqualTo(fact);
  }

  @Test
  void invalidReferenceHasASafeReasonAndDoesNotReturnPartialEvents() throws Exception {
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT
            + ","
            + EVENT.replace("\"factReference\":1", "\"factReference\":99")
            + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY))
        .isInstanceOfSatisfying(
            PortfolioNewsEventExtractor.ExtractionFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo("INVALID_QUOTE_REFERENCE"));
  }

  @Test
  void retainsAnnouncedPlansWithoutStoringFutureScheduleAsAnOccurredDate() throws Exception {
    String planned =
        "Acme Corp plans to sign the Aurora battery supply contract on November 26, 2026.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/plan",
            new PortfolioAnalysisSourceDocument("title", planned, TODAY));
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT
                .replace("2026-11-20", "2026-11-26")
                .replace(
                    "signed the Aurora battery supply contract",
                    "plans to sign the Aurora battery supply contract")
            + "]}");
    var event = client.extract(input, TODAY).getFirst();
    assertThat(event.occurredOn()).isNull();
    assertThat(event.factQuote()).isEqualTo(planned).contains("plans to");
    assertThat(event.identityQuote()).contains("plans to");
  }

  @Test
  void futurePublicationDatesAndUnverifiedCorrectionsStillFail() throws Exception {
    enqueue("completed", "{\"events\":[" + EVENT.replace("2026-11-20", "2026-11-26") + "]}");
    var futureSource =
        PortfolioNewsCollection.Source.from(
            "https://example.com/future",
            new PortfolioAnalysisSourceDocument("title", FACT, TODAY.plusDays(1)));
    assertThatThrownBy(() -> client.extract(futureSource, TODAY))
        .isInstanceOfSatisfying(
            PortfolioNewsEventExtractor.ExtractionFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo("INVALID_EVENT_DATE"));
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT.replace("\"correctionReference\":null", "\"correctionReference\":1")
            + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY))
        .isInstanceOfSatisfying(
            PortfolioNewsEventExtractor.ExtractionFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo("CORRECTION_UNVERIFIED"));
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
    assertThat(client.version()).isEqualTo("portfolio-events-v7/test-model");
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
  void inventedIdentityIsReplacedByOriginalFactWhileDatesAndDuplicateKeysRemainValidated()
      throws Exception {
    enqueue("completed", "{\"events\":[" + EVENT.replace("Aurora", "Invented") + "]}");
    var recovered = client.extract(source, TODAY).getFirst();
    assertThat(recovered.identityQuote()).isEqualTo(FACT).doesNotContain("Invented");
    assertThat(recovered.factQuote()).isEqualTo(FACT);
    enqueue("completed", "{\"events\":[" + EVENT.replace("2026-11-20", "2026-11-21") + "]}");
    var withoutUnverifiedDate = client.extract(source, TODAY).getFirst();
    assertThat(withoutUnverifiedDate.occurredOn()).isNull();
    assertThat(withoutUnverifiedDate.factQuote()).isEqualTo(FACT);
    enqueue("completed", "{\"events\":[" + EVENT + "," + EVENT + "]}");
    assertThatThrownBy(() -> client.extract(source, TODAY)).isInstanceOf(BusinessException.class);
  }

  @Test
  void refusalNeverBecomesNoEvents() throws Exception {
    server.enqueue(
        new MockResponse()
            .setHeader("Content-Type", "application/json")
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
            .setHeader("Content-Type", "application/json")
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
