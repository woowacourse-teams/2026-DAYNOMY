package org.grit.daynomy.portfolio.ai;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

class PortfolioNewsSearchClientTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final MockWebServer server = new MockWebServer();
  private PortfolioNewsSearchClient client;
  private final PortfolioNewsTarget target = new PortfolioNewsTarget("asset:1", "삼성전자");
  private final LocalDate date = LocalDate.of(2026, 11, 25);

  @BeforeEach
  void setup() throws Exception {
    server.start();
    client =
        new PortfolioNewsSearchClient(
            RestClient.builder(), server.url("/").toString(), "test-key", "test-model");
  }

  @AfterEach
  void close() throws Exception {
    server.shutdown();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void failedSearchIsNotReportedAsAnEmptySuccessButValidCandidatesSurvive(boolean candidate)
      throws Exception {
    var urls = candidate ? List.of("https://press.example/verified") : List.<String>of();
    var root =
        mapper.readTree(
            response(
                "completed",
                true,
                "completed",
                urls,
                mapper.writeValueAsString(Map.of("urls", urls))));
    ((com.fasterxml.jackson.databind.node.ArrayNode) root.path("output"))
        .addObject()
        .put("type", "web_search_call")
        .put("status", "failed")
        .putObject("action")
        .put("type", "search");
    server.enqueue(new MockResponse().setBody(root.toString()));
    if (candidate) assertThat(client.search(target, date)).containsExactlyElementsOf(urls);
    else
      assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @Test
  void evidenceRecoveryExcludesPreviouslyReadArticleButKeepsOtherArticleOnSameHost()
      throws Exception {
    var old = "https://press.example/old-story";
    var fresh = "https://press.example/fresh-story";
    server.enqueue(
        new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(old, fresh),
                    mapper.writeValueAsString(Map.of("urls", List.of(old, fresh))))));
    assertThat(client.searchForEvidence(target, date, List.of(old))).containsExactly(fresh);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var input = mapper.readTree(request.path("input").asText());
    assertThat(input.path("excludedUrls").get(0).asText()).isEqualTo(old);
    assertThat(input.path("previousCandidateFailures").get(0).asText())
        .isEqualTo("NO_USABLE_EVENT");
    assertThat(input.path("excludedHosts").isEmpty()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"citation", "open_page", "find_in_page", "later_search"})
  void gathersVerifiedMetadataAcrossTheWholeResponseBeforeRejectingMissingSources(String form)
      throws Exception {
    var url = "https://press.example/verified-article";
    var root =
        (ObjectNode)
            mapper.readTree(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(),
                    mapper.writeValueAsString(Map.of("urls", List.of(url)))));
    var output = (com.fasterxml.jackson.databind.node.ArrayNode) root.path("output");
    ((ObjectNode) output.get(0).path("action")).remove("sources");
    if (form.equals("citation")) {
      ((ObjectNode) output.get(1).path("content").get(0))
          .putArray("annotations")
          .addObject()
          .put("type", "url_citation")
          .put("url", url)
          .put("title", "Article")
          .put("start_index", 0)
          .put("end_index", 10);
    } else {
      var action =
          output
              .addObject()
              .put("type", "web_search_call")
              .put("status", "completed")
              .putObject("action")
              .put("type", form.equals("later_search") ? "search" : form);
      if (form.equals("later_search"))
        action.putArray("sources").addObject().put("type", "url").put("url", url);
      else action.put("url", url);
    }
    server.enqueue(new MockResponse().setBody(root.toString()));
    assertThat(client.search(target, date)).containsExactly(url);
    // 새 메타데이터 경로도 실패 호스트 제외 규칙을 우회하지 않는다.
    server.enqueue(new MockResponse().setBody(root.toString()));
    assertThatThrownBy(() -> client.searchAlternative(target, date, List.of(url), List.of(url)))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void unrelatedAnnotationsCannotAuthenticateAnInventedUrl() throws Exception {
    var url = "https://press.example/unverified";
    var root =
        mapper.readTree(
            response(
                "completed",
                true,
                "completed",
                List.of(),
                mapper.writeValueAsString(Map.of("urls", List.of(url)))));
    ((ObjectNode) root.path("output").get(1).path("content").get(0))
        .putArray("annotations")
        .addObject()
        .put("type", "file_citation")
        .put("url", url);
    server.enqueue(new MockResponse().setBody(root.toString()));
    assertThatThrownBy(() -> client.search(target, date))
        .isInstanceOf(PortfolioNewsSearchClient.CandidatesRejected.class);
  }

  @Test
  void completedSearchCandidatesSurviveAnotherFailedPageOpenAndMissingFinalMessage()
      throws Exception {
    var url = "https://press.example/verified";
    var root = mapper.readTree(response("completed", true, "completed", List.of(url), "{}"));
    var output = (com.fasterxml.jackson.databind.node.ArrayNode) root.path("output");
    output.remove(1);
    output
        .addObject()
        .put("type", "web_search_call")
        .put("status", "failed")
        .putObject("action")
        .put("type", "open_page")
        .put("url", "https://other.example/unverified");
    server.enqueue(new MockResponse().setBody(root.toString()));
    assertThat(client.search(target, date)).containsExactly(url);
  }

  @Test
  void failedPageOpenDoesNotAuthenticateItsUrl() throws Exception {
    var url = "https://press.example/unverified";
    var root =
        mapper.readTree(
            response(
                "completed",
                true,
                "completed",
                List.of(),
                mapper.writeValueAsString(Map.of("urls", List.of(url)))));
    ((com.fasterxml.jackson.databind.node.ArrayNode) root.path("output"))
        .addObject()
        .put("type", "web_search_call")
        .put("status", "failed")
        .putObject("action")
        .put("type", "open_page")
        .put("url", url);
    server.enqueue(new MockResponse().setBody(root.toString()));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @Test
  void rejectedCandidatesExposeSafeReasonsAndRecoveryKeepsOriginalValidation() throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(),
                    "{\"urls\":[\"https://example.com/\",\"https://example.com/invented?token=secret\"]}")));
    var failure =
        catchThrowableOfType(
            () -> client.search(target, date), PortfolioNewsSearchClient.CandidatesRejected.class);
    assertThat(failure.reasons()).containsExactly("INVALID_ARTICLE_URL", "UNCONSULTED_URL");
    server.takeRequest(1, TimeUnit.SECONDS);
    var valid = "https://press.example/verified-article";
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(valid),
                    mapper.writeValueAsString(Map.of("urls", List.of(valid))))));
    assertThat(client.searchRejectedCandidates(target, date, failure)).containsExactly(valid);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var input = mapper.readTree(request.path("input").asText());
    assertThat(input.path("previousCandidateFailures").toString())
        .contains("INVALID_ARTICLE_URL", "UNCONSULTED_URL")
        .doesNotContain("secret");
    assertThat(input.path("from").asText()).isEqualTo("2026-11-19");
    assertThat(input.path("through").asText()).isEqualTo("2026-11-25");
    assertThat(request.path("max_tool_calls").asInt()).isEqualTo(4);
    assertThat(request.path("instructions").asText()).contains("검색 도구가 반환한 주소를 그대로");
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(),
                    mapper.writeValueAsString(Map.of("urls", List.of(valid))))));
    assertThatThrownBy(() -> client.searchRejectedCandidates(target, date, failure))
        .isInstanceOf(PortfolioNewsSearchClient.CandidatesRejected.class);
  }

  @Test
  void acceptsOnlyConsultedArticleUrlsAndBoundsSearchWork() throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of("https://example.com/article?utm_source=x"),
                    "{\"urls\":[\"https://example.com/article\"]}")));
    assertThat(client.search(target, date)).containsExactly("https://example.com/article");
    var request = server.takeRequest(1, TimeUnit.SECONDS);
    var body = mapper.readTree(request.getBody().readUtf8());
    assertThat(body.path("instructions").asText()).contains("독립 언론의 취재 보도를 우선", "보조 근거");
    assertThat(body.path("tools").get(0).path("filters").path("allowed_domains").toString())
        .contains("yna.co.kr", "techcrunch.com", "arstechnica.com")
        .doesNotContain("apnews.com", "bloomberg.com");
    assertThat(body.path("max_tool_calls").asInt()).isEqualTo(4);
    assertThat(body.path("reasoning").path("effort").asText()).isEqualTo("low");
    assertThat(body.path("max_output_tokens").asInt()).isEqualTo(3000);
    assertThat(body.path("store").asBoolean()).isFalse();
    assertThat(body.path("include").toString()).contains("web_search_call.action.sources");
    assertThat(mapper.readTree(body.path("input").asText()).path("from").asText())
        .isEqualTo("2026-11-19");
  }

  @Test
  void identitySearchHasNoNewsDateWindowAndStillRequiresConsultedSources() throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(response("completed", true, "completed", List.of(), "{\"urls\":[]}")));
    assertThat(client.searchIdentity(target, date)).isEmpty();
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    assertThat(mapper.readTree(request.path("input").asText()).has("from")).isFalse();
    assertThat(request.path("instructions").asText()).contains("거래소", "추측하지");
    server.enqueue(
        new MockResponse()
            .setBody(response("completed", false, "completed", List.of(), "{\"urls\":[]}")));
    assertThatThrownBy(() -> client.searchIdentity(target, date))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void completedSearchWithNoCandidatesIsEmptyButMissingSearchIsFailure() throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(response("completed", true, "completed", List.of(), "{\"urls\":[]}")));
    assertThat(client.search(target, date)).isEmpty();
    server.enqueue(
        new MockResponse()
            .setBody(response("completed", false, "completed", List.of(), "{\"urls\":[]}")));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing_sources", "open_page"})
  void missingSearchMetadataDoesNotBecomeNoNews(String defect) throws Exception {
    var root =
        mapper.readTree(response("completed", true, "completed", List.of(), "{\"urls\":[]}"));
    var action = (ObjectNode) root.path("output").get(0).path("action");
    if ("missing_sources".equals(defect)) action.remove("sources");
    else action.put("type", "open_page");
    server.enqueue(new MockResponse().setBody(root.toString()));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://example.com/invented",
        "https://example.com/",
        "https://user:secret@example.com/article",
        "file:///tmp/article"
      })
  void rejectsUnconsultedOrNonArticleUrls(String url) throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of("https://example.com/article"),
                    mapper.writeValueAsString(Map.of("urls", List.of(url))))));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"null", "{}", "invalid", "{\"urls\":null}", "{\"urls\":[1]}"})
  void malformedOutputNeverBecomesNoNews(String output) throws Exception {
    server.enqueue(
        new MockResponse().setBody(response("completed", true, "completed", List.of(), output)));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @Test
  void incompleteOrFailedSearchIsNotEmpty() throws Exception {
    server.enqueue(
        new MockResponse()
            .setBody(response("incomplete", true, "completed", List.of(), "{\"urls\":[]}")));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
    server.enqueue(
        new MockResponse()
            .setBody(response("completed", true, "failed", List.of(), "{\"urls\":[]}")));
    assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
  }

  @Test
  void providerFailureIsNotRetriedOutsideTheReservedBudget() {
    server.enqueue(new MockResponse().setResponseCode(429).setBody("private provider error"));
    assertThatThrownBy(() -> client.search(target, date))
        .isInstanceOf(HttpStatusCodeException.class);
    assertThat(server.getRequestCount()).isEqualTo(1);
  }

  @Test
  void invalidCandidateDoesNotDiscardAnotherVerifiedArticle() throws Exception {
    var valid = "https://press.example/news-story";
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(valid),
                    mapper.writeValueAsString(
                        Map.of("urls", List.of("https://invented.example/secret-story", valid))))));
    assertThat(client.search(target, date)).containsExactly(valid);
  }

  @Test
  void distinctConsultedArticlesFromTheSamePublisherArePreserved() throws Exception {
    var urls =
        List.of(
            "https://www.sec.gov/filing-one",
            "https://sec.gov/filing-two",
            "https://press.example/news-story");
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    urls,
                    mapper.writeValueAsString(Map.of("urls", urls)))));
    assertThat(client.search(target, date)).containsExactlyElementsOf(urls);
  }

  @Test
  void emptyInitialSearchCanExpandBeyondPreferredPublishers() throws Exception {
    var url = "https://www.reuters.com/technology/verified-article-2026-11-25";
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(url),
                    mapper.writeValueAsString(Map.of("urls", List.of(url))))));
    assertThat(client.searchForEvidence(target, date, List.of())).containsExactly(url);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    assertThat(request.path("tools").get(0).path("filters").path("allowed_domains").toString())
        .contains("reuters.com", "apnews.com", "yna.co.kr", "techcrunch.com");
  }

  @Test
  void evidenceRecoveryExcludesFailedHostWhileRetainingPriorArticleExclusions() throws Exception {
    var failed = "https://apnews.com/article/failed-story";
    var previous = "https://techcrunch.com/2026/11/25/old-story";
    var fresh = "https://techcrunch.com/2026/11/25/new-story";
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(failed, previous, fresh),
                    mapper.writeValueAsString(Map.of("urls", List.of(failed, previous, fresh))))));
    assertThat(client.searchForEvidence(target, date, List.of(failed), List.of(previous)))
        .containsExactly(fresh);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var domains = request.path("tools").get(0).path("filters").path("allowed_domains").toString();
    assertThat(domains)
        .contains("techcrunch.com", "arstechnica.com", "theverge.com")
        .doesNotContain("apnews.com");
    var input = mapper.readTree(request.path("input").asText());
    assertThat(input.path("excludedHosts").toString()).contains("apnews.com");
    assertThat(input.path("excludedUrls").toString()).contains(previous);
    assertThat(input.path("previousCandidateFailures").toString()).contains("NO_USABLE_EVENT");
  }

  @Test
  void recoveryRemovesUnavailablePublishersFromSearchToolDomains() throws Exception {
    var fresh = "https://en.yna.co.kr/view/AEN20261125000100320";
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    List.of(fresh),
                    mapper.writeValueAsString(Map.of("urls", List.of(fresh))))));

    assertThat(
            client.searchAlternative(
                target,
                date,
                List.of(
                    "https://apnews.com/article/failed-story",
                    "https://www.bloomberg.com/news/failed-story"),
                List.of()))
        .containsExactly(fresh);
    var request = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var domains = request.path("tools").get(0).path("filters").path("allowed_domains").toString();
    assertThat(domains)
        .contains("yna.co.kr", "reuters.com")
        .doesNotContain("apnews.com", "bloomberg.com");
  }

  @Test
  void recoveryEnforcesFailedHostsAndAlreadyUsedUrlsEvenWhenModelIgnoresInstructions()
      throws Exception {
    var failed = "https://www.sec.gov/filing-one";
    var used = "https://press.example/used-story";
    var fresh = "https://other.example/fresh-story";
    var urls = List.of("https://sub.sec.gov/filing-two", used, fresh);
    server.enqueue(
        new MockResponse()
            .setBody(
                response(
                    "completed",
                    true,
                    "completed",
                    urls,
                    mapper.writeValueAsString(Map.of("urls", urls)))));
    assertThat(client.searchAlternative(target, date, List.of(failed), List.of(failed, used)))
        .containsExactly(fresh);
    var body = mapper.readTree(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
    var input = mapper.readTree(body.path("input").asText());
    assertThat(input.path("excludedHosts").toString()).contains("sec.gov");
    assertThat(input.path("excludedUrls").toString()).contains(used);
    assertThat(input.path("from").asText()).isEqualTo("2026-11-19");
  }

  @Test
  void validationLogsDistinguishMalformedJsonAndUnconsultedUrlsWithoutResponseBody()
      throws Exception {
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(PortfolioNewsSearchClient.class);
    var logs =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      server.enqueue(new MockResponse().setBody("private-provider-response"));
      assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
      server.enqueue(
          new MockResponse()
              .setBody(
                  response(
                      "completed",
                      true,
                      "completed",
                      List.of(),
                      "{\"urls\":[\"https://example.com/private-query?token=secret\"]}")));
      assertThatThrownBy(() -> client.search(target, date)).isInstanceOf(BusinessException.class);
      var fields =
          logs.list.stream()
              .flatMap(e -> e.getKeyValuePairs().stream())
              .map(Object::toString)
              .toList();
      assertThat(String.join(" ", fields))
          .contains("INVALID_JSON", "UNCONSULTED_URL", "NO_USABLE_CANDIDATE")
          .doesNotContain("private-provider-response", "private-query", "secret", "test-key");
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  private String response(
      String status, boolean searched, String searchStatus, List<String> urls, String output)
      throws Exception {
    var items = new java.util.ArrayList<Map<String, Object>>();
    if (searched)
      items.add(
          Map.of(
              "type",
              "web_search_call",
              "status",
              searchStatus,
              "action",
              Map.of(
                  "type",
                  "search",
                  "sources",
                  urls.stream().map(url -> Map.of("url", url)).toList())));
    items.add(
        Map.of(
            "type", "message", "content", List.of(Map.of("type", "output_text", "text", output))));
    return mapper.writeValueAsString(Map.of("status", status, "output", items));
  }
}
