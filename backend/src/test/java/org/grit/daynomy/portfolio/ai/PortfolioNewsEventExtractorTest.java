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
  void sameFactWithAdjacentContextIsNotAConflict() throws Exception {
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/story",
            new PortfolioAnalysisSourceDocument(
                "title", FACT + " Deliveries will start in December.", TODAY));
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT
            + ","
            + EVENT.replace("\"factReference\":1", "\"factReference\":3")
            + "]}");
    var result = client.extract(input, TODAY);
    assertThat(result).hasSize(1);
    assertThat(result.getFirst().factQuote()).contains("Deliveries will start");
  }

  @Test
  void uppercaseIdentityRemainsStable() throws Exception {
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT.replace(
                "signed the Aurora battery supply contract",
                "SIGNED THE AURORA BATTERY SUPPLY CONTRACT")
            + "]}");
    assertThat(client.extract(source, TODAY).getFirst().identityQuote())
        .isEqualTo("SIGNED THE AURORA BATTERY SUPPLY CONTRACT");
  }

  @Test
  void correctionForAnotherCompanyCannotUseAnAdjacentFact() throws Exception {
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/story",
            new PortfolioAnalysisSourceDocument(
                "title", "Correction: Beta misstated its revenue. " + FACT, TODAY));
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT
                .replace("\"factReference\":1", "\"factReference\":2")
                .replace("\"correctionReference\":null", "\"correctionReference\":3")
            + "]}");
    assertThatThrownBy(() -> client.extract(input, TODAY))
        .isInstanceOfSatisfying(
            PortfolioNewsEventExtractor.ExtractionFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo("CORRECTION_UNVERIFIED"));
  }

  @Test
  void repeatedSentenceUsesItsActualOccurrenceForAdjacentContext() throws Exception {
    String sentence = "Acme issued its report.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/story",
            new PortfolioAnalysisSourceDocument(
                "title",
                sentence
                    + " Unrelated background was reported. "
                    + sentence
                    + " It signed a supply agreement.",
                TODAY));
    enqueue("completed", "{\"events\":[]}");
    client.extract(input, TODAY);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var quotes = mapper.readTree(request.path("input").asText()).path("quotes");
    assertThat(quotes.toString()).contains(sentence + " It signed a supply agreement.");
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
  void invalidReferenceDoesNotDiscardVerifiedEvents() throws Exception {
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT
            + ","
            + EVENT.replace("\"factReference\":1", "\"factReference\":99")
            + "]}");
    assertThat(client.extract(source, TODAY))
        .singleElement()
        .satisfies(event -> assertThat(event.factQuote()).isEqualTo(FACT));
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
    assertThat(client.version()).isEqualTo("portfolio-events-v9/test-model");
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
  void inventedIdentityIsReplacedByOriginalFactAndIdenticalEventsAreDeduplicated()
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
    assertThat(client.extract(source, TODAY)).hasSize(1);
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

  @ParameterizedTest
  @ValueSource(strings = {"subject", "reference", "date", "kind", "correction", "shape"})
  void rejectsOnlyTheInvalidCandidateRegardlessOfItsPosition(String invalidField) throws Exception {
    String invalid =
        switch (invalidField) {
          case "subject" -> EVENT.replace("Acme Corp", "Unrelated issuer");
          case "reference" -> EVENT.replace("\"factReference\":1", "\"factReference\":99");
          case "date" -> EVENT.replace("2026-11-20", "not-a-date");
          case "kind" -> EVENT.replace("CONTRACT", "UNKNOWN");
          case "correction" ->
              EVENT.replace("\"correctionReference\":null", "\"correctionReference\":1");
          default -> "null";
        };
    for (String subject : List.of("Acme Corp", "Contoso Ltd", "가나다전자", "ABC 반도체")) {
      String valid = EVENT.replace("Acme Corp", subject);
      String rejected = invalid.replace("Acme Corp", subject);
      String fact = FACT.replace("Acme Corp", subject);
      var input =
          PortfolioNewsCollection.Source.from(
              "https://example.com/report",
              new PortfolioAnalysisSourceDocument("title", fact, TODAY));
      for (String candidates : List.of(rejected + "," + valid, valid + "," + rejected)) {
        enqueue("completed", "{\"events\":[" + candidates + "]}");
        assertThat(client.extract(input, TODAY))
            .singleElement()
            .satisfies(event -> assertThat(event.factQuote()).isEqualTo(fact));
      }
      enqueue("completed", "{\"events\":[" + rejected + "]}");
      assertThatThrownBy(() -> client.extract(input, TODAY))
          .isInstanceOf(PortfolioNewsEventExtractor.ExtractionFailure.class);
    }
  }

  @Test
  void actualNewsSubjectMismatchHasSpecificReasonAndPreservesAnotherVerifiedEvent()
      throws Exception {
    String fact = "29일 업계에 따르면 SK하이닉스는 이번 주 2027년도 정기 임원인사와 조직개편을 단행할 예정이다.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/news", new PortfolioAnalysisSourceDocument("조직개편", fact, TODAY));
    String valid =
        """
        {"subject":"SK하이닉스","kind":"GOVERNANCE","occurredOn":null,
         "identityQuote":"이번 주 2027년도 정기 임원인사와 조직개편을 단행할 예정이다",
         "factReference":1,"correctionReference":null}
        """;
    // 실제 확보한 원문에, 원문에 없는 영문 주체를 선택하는 실패 형태를 재현한다.
    String invalid = valid.replace("SK하이닉스", "SK hynix");
    enqueue("completed", "{\"events\":[" + invalid + "]}");
    assertThatThrownBy(() -> client.extract(input, TODAY))
        .isInstanceOfSatisfying(
            PortfolioNewsEventExtractor.ExtractionFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo("SUBJECT_NOT_IN_FACT"));
    enqueue("completed", "{\"events\":[" + invalid + "," + valid + "]}");
    assertThat(client.extract(input, TODAY))
        .singleElement()
        .satisfies(event -> assertThat(event.factQuote()).isEqualTo(fact));
  }

  @Test
  void conflictingCandidatesDoNotDiscardAnIndependentVerifiedEvent() throws Exception {
    String second =
        "Acme Corp signed the Aurora battery supply contract on November 20, 2026, for a different amount.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/conflict",
            new PortfolioAnalysisSourceDocument("title", FACT + " " + second, TODAY));
    String conflicting = EVENT.replace("\"factReference\":1", "\"factReference\":2");
    // 독립 사건은 같은 인용문에서도 서로 다른 식별 문구를 사용한다.
    String independent =
        EVENT.replace(
            "signed the Aurora battery supply contract",
            "Aurora battery supply contract on November 20");
    enqueue("completed", "{\"events\":[" + EVENT + "," + conflicting + "," + independent + "]}");
    assertThat(client.extract(input, TODAY))
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.identityQuote())
                    .isEqualTo("Aurora battery supply contract on November 20"));
    enqueue("completed", "{\"events\":[" + EVENT + "," + conflicting + "]}");
    assertThatThrownBy(() -> client.extract(input, TODAY))
        .isInstanceOfSatisfying(
            PortfolioNewsEventExtractor.ExtractionFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo("CONFLICTING_EVENT"));
  }

  @Test
  void logsCandidateReasonAndCountsWithoutOriginalTextOrModelOutput() throws Exception {
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(PortfolioNewsEventExtractor.class);
    var appender =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      enqueue(
          "completed",
          "{\"events\":["
              + EVENT.replace("Acme Corp", "Private invalid subject")
              + ","
              + EVENT
              + "]}");
      client.extract(source, TODAY);
      var rejected =
          appender.list.stream()
              .filter(
                  log ->
                      log.getKeyValuePairs() != null
                          && log.getKeyValuePairs().stream()
                              .anyMatch(pair -> "portfolio.news.event.rejected".equals(pair.value)))
              .findFirst()
              .orElseThrow();
      assertThat(rejected.getKeyValuePairs())
          .anySatisfy(
              pair -> {
                assertThat(pair.key).isEqualTo("reason");
                assertThat(pair.value).isEqualTo("SUBJECT_NOT_IN_FACT");
              });
      var summary =
          appender.list.stream()
              .filter(
                  log ->
                      log.getKeyValuePairs() != null
                          && log.getKeyValuePairs().stream()
                              .anyMatch(
                                  pair ->
                                      "portfolio.news.events.validation.completed"
                                          .equals(pair.value)))
              .findFirst()
              .orElseThrow();
      assertThat(summary.getKeyValuePairs())
          .anySatisfy(
              pair -> {
                assertThat(pair.key).isEqualTo("acceptedCount");
                assertThat(pair.value).isEqualTo(1);
              })
          .anySatisfy(
              pair -> {
                assertThat(pair.key).isEqualTo("rejectedCount");
                assertThat(pair.value).isEqualTo(1);
              });
      assertThat(
              appender.list.stream()
                  .map(log -> log.getFormattedMessage() + log.getKeyValuePairs())
                  .toList())
          .allSatisfy(
              message ->
                  assertThat(message).doesNotContain(FACT, "Private invalid subject", "test-key"));
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void preservesActorAndValidatesRelatedCompaniesAgainstTheSelectedFact() throws Exception {
    String fact = "Acme and Beta signed a joint battery supply contract on November 20, 2026.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/joint",
            new PortfolioAnalysisSourceDocument(
                "title", fact + " Contoso is mentioned in a separate comparison.", TODAY));
    String event =
        """
        {"subject":"Acme and Beta","kind":"CONTRACT","occurredOn":null,
         "identityQuote":"signed a joint battery supply contract","factReference":1,
         "correctionReference":null,"relatedCompanies":["Acme","Beta","Contoso"]}
        """;
    enqueue("completed", "{\"events\":[" + event + "]}");
    var result = client.extract(input, TODAY).getFirst();
    assertThat(result.subject()).isEqualTo("Acme and Beta");
    assertThat(result.relatedCompanies()).containsExactly("Acme", "Beta");
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    assertThat(request.path("instructions").asText()).contains("단순 비교", "직접 대상", "주체는 바꾸지");
    assertThat(
            request
                .path("text")
                .path("format")
                .path("schema")
                .path("properties")
                .path("events")
                .path("items")
                .path("required")
                .toString())
        .contains("relatedCompanies");
  }

  @Test
  void malformedRelatedCompanyListDoesNotDiscardTheVerifiedEvent() throws Exception {
    enqueue(
        "completed",
        "{\"events\":["
            + EVENT.replace(
                "\"correctionReference\":null",
                "\"correctionReference\":null,\"relatedCompanies\":\"Acme Corp\"")
            + "]}");
    var event = client.extract(source, TODAY).getFirst();
    assertThat(event.factQuote()).isEqualTo(FACT);
    assertThat(event.relatedCompanies()).isEmpty();
  }

  @Test
  void repeatedSameFactMergesRelatedCompaniesWithoutTreatingThemAsConflictingClaims()
      throws Exception {
    String body = "Acme and Beta signed a joint battery supply contract on November 20, 2026.";
    var input =
        PortfolioNewsCollection.Source.from(
            "https://example.com/joint", new PortfolioAnalysisSourceDocument("title", body, TODAY));
    String event =
        """
        {"subject":"Acme and Beta","kind":"CONTRACT","occurredOn":null,
         "identityQuote":"signed a joint battery supply contract","factReference":1,
         "correctionReference":null,"relatedCompanies":["Acme"]}
        """;
    enqueue(
        "completed",
        "{\"events\":[" + event + "," + event.replace("[\"Acme\"]", "[\"Beta\"]") + "]}");
    assertThat(client.extract(input, TODAY))
        .singleElement()
        .satisfies(result -> assertThat(result.relatedCompanies()).containsExactly("Acme", "Beta"));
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
