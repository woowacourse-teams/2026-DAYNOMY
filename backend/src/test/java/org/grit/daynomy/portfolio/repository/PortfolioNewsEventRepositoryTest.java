package org.grit.daynomy.portfolio.repository;

import static org.assertj.core.api.Assertions.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsEvent;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@ActiveProfiles("test")
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PortfolioNewsEventRepository.class)
class PortfolioNewsEventRepositoryTest extends SharedDatabaseTest {
  private static final Instant NOW = Instant.parse("2026-11-25T14:59:00Z");
  private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);
  private static final String FACT =
      "Acme Corp signed the Aurora battery supply contract on November 20, 2026.";
  private static final String IDENTITY = "signed the Aurora battery supply contract";
  @Autowired private PortfolioNewsEventRepository repository;
  @Autowired private JdbcClient jdbc;

  @Test
  void completedAndEmptySnapshotsAreNotRepeatedButNewVersionIsEligible() {
    var source = seed("https://example.com/one", FACT, NOW);
    var id = repository.claim(source.key(), "v1", NOW, 18).orElseThrow();
    assertThat(repository.complete(id, source, "v1", List.of(event(source, null)), NOW)).isTrue();
    assertThat(repository.pending("v1", NOW.plusSeconds(7200), 10)).isEmpty();
    assertThat(repository.claim(source.key(), "v1", NOW.plusSeconds(7200), 18)).isEmpty();
    var second = repository.claim(source.key(), "v2", NOW.plusSeconds(7200), 18).orElseThrow();
    repository.complete(second, source, "v2", List.of(), NOW.plusSeconds(7200));
    assertThat(repository.pending("v2", NOW.plusSeconds(14400), 10)).isEmpty();
    repository.maintain(NOW.plusSeconds(864000), NOW.plusSeconds(100));
    assertThat(repository.pending("v1", NOW.plusSeconds(864000), 10)).isEmpty();
  }

  @Test
  void failuresCountTowardDailyLimitAndRetryAtMostOnceAfterAnHour() {
    var one = seed("https://example.com/one", FACT, NOW);
    var two = seed("https://example.com/two", FACT, NOW);
    var id = repository.claim(one.key(), "v1", NOW, 1).orElseThrow();
    repository.fail(id, "INVALID_EVENT_RESPONSE", NOW);
    assertThat(repository.claim(two.key(), "v1", NOW, 1)).isEmpty();
    assertThat(repository.claim(one.key(), "v1", NOW.plusSeconds(120), 18)).isEmpty();
    assertThat(repository.claim(two.key(), "v1", NOW.plusSeconds(120), 1)).isPresent();
    repository.maintain(NOW.plusSeconds(3600), NOW.minusSeconds(86400));
    var retry = repository.claim(one.key(), "v1", NOW.plusSeconds(3600), 18).orElseThrow();
    repository.fail(retry, "INVALID_EVENT_RESPONSE", NOW.plusSeconds(3600));
    assertThat(repository.claim(one.key(), "v1", NOW.plusSeconds(7200), 18)).isEmpty();
  }

  @Test
  void expiredOrDeletedSourceCannotPublishLateResults() {
    var source = seed("https://example.com/one", FACT, NOW);
    var id = repository.claim(source.key(), "v1", NOW, 18).orElseThrow();
    repository.maintain(NOW.plusSeconds(301), NOW.minusSeconds(86400));
    assertThat(
            repository.complete(
                id, source, "v1", List.of(event(source, null)), NOW.plusSeconds(302)))
        .isFalse();
    assertThat(count("portfolio_news_events")).isZero();
    var retry = repository.claim(source.key(), "v1", NOW.plusSeconds(3600), 18).orElseThrow();
    jdbc.sql("DELETE FROM portfolio_news_sources WHERE source_key=:key")
        .param("key", source.key())
        .update();
    assertThat(
            repository.complete(
                retry, source, "v1", List.of(event(source, null)), NOW.plusSeconds(3601)))
        .isFalse();
    assertThat(
            jdbc.sql("SELECT failure_reason FROM portfolio_news_event_extractions WHERE id=:id")
                .param("id", retry)
                .query(String.class)
                .single())
        .isEqualTo("SOURCE_EXPIRED");
  }

  @Test
  void preservesEvidenceHistoryForAdditionalSourcesRevisionsAndCorrections() {
    var initial = seed("https://example.com/one", FACT, NOW);
    complete(initial, null, NOW);
    var additional = seed("https://media.example.com/two", FACT, NOW.plusSeconds(1));
    complete(additional, null, NOW.plusSeconds(1));
    var revision =
        seed(
            "https://example.com/one",
            FACT + " Additional details were provided.",
            NOW.plusSeconds(2));
    complete(revision, null, NOW.plusSeconds(2));
    String correction =
        "Correction: Acme Corp signed the Aurora battery supply contract for a revised value.";
    var corrected = seed("https://example.com/one", FACT + " " + correction, NOW.plusSeconds(3));
    complete(corrected, correction, NOW.plusSeconds(3));
    assertThat(count("portfolio_news_events")).isEqualTo(1);
    assertThat(count("portfolio_news_event_evidence")).isEqualTo(4);
    assertThat(
            jdbc.sql("SELECT change_kind FROM portfolio_news_event_evidence ORDER BY observed_at")
                .query(String.class)
                .list())
        .containsExactly("INITIAL", "ADDITIONAL_SOURCE", "SOURCE_REVISION", "CORRECTION");
    assertThat(
            jdbc.sql(
                    "SELECT previous_source_key FROM portfolio_news_event_evidence WHERE source_key=:key")
                .param("key", corrected.key())
                .query(String.class)
                .single())
        .isEqualTo(revision.key());
    assertThat(
            jdbc.sql("SELECT fact_quote FROM portfolio_news_event_evidence WHERE source_key=:key")
                .param("key", initial.key())
                .query(String.class)
                .single())
        .isEqualTo(FACT);
    jdbc.sql("DELETE FROM portfolio_news_sources").update();
    repository.maintain(NOW.plusSeconds(5), NOW.minusSeconds(1));
    assertThat(count("portfolio_news_events")).isZero();
    assertThat(count("portfolio_news_event_evidence")).isZero();
    // 보관 만료가 당일 사용한 호출 횟수를 지우지는 않는다.
    assertThat(count("portfolio_news_event_extractions")).isEqualTo(4);
  }

  @Test
  void aLaterProcessedOlderSnapshotDoesNotPointToANewerRevision() {
    var older = seed("https://example.com/one", FACT, NOW);
    var newer = seed("https://example.com/one", FACT + " Updated text.", NOW.plusSeconds(1));
    complete(newer, null, NOW.plusSeconds(2));
    complete(older, null, NOW.plusSeconds(3));
    assertThat(
            jdbc.sql(
                    "SELECT count(*) FROM portfolio_news_event_evidence WHERE source_key=:key AND previous_source_key IS NOT NULL")
                .param("key", older.key())
                .query(Long.class)
                .single())
        .isZero();
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void concurrentWorkersReserveOnlyOneExtraction() throws Exception {
    var source = seed("https://example.com/one", FACT, NOW);
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var one =
          workers.submit(
              () -> {
                start.await();
                return repository.claim(source.key(), "v1", NOW, 18);
              });
      var two =
          workers.submit(
              () -> {
                start.await();
                return repository.claim(source.key(), "v1", NOW, 18);
              });
      start.countDown();
      assertThat(
              List.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS)).stream()
                  .filter(Optional::isPresent)
                  .count())
          .isEqualTo(1);
    }
  }

  private void complete(PortfolioNewsCollection.Source source, String correction, Instant now) {
    var id = repository.claim(source.key(), "v1", now, 18).orElseThrow();
    assertThat(repository.complete(id, source, "v1", List.of(event(source, correction)), now))
        .isTrue();
  }

  private PortfolioNewsEvent event(PortfolioNewsCollection.Source source, String correction) {
    return PortfolioNewsEvent.verify(
        source,
        new PortfolioNewsEvent.Draft(
            "Acme Corp",
            PortfolioNewsEvent.Kind.CONTRACT,
            LocalDate.of(2026, 11, 20),
            IDENTITY,
            FACT,
            correction),
        TODAY);
  }

  private PortfolioNewsCollection.Source seed(String url, String body, Instant collected) {
    var source =
        PortfolioNewsCollection.Source.from(
            url, new PortfolioAnalysisSourceDocument("title", body, LocalDate.of(2026, 11, 21)));
    jdbc.sql(
            """
        INSERT INTO portfolio_news_sources(source_key,url,title,body,body_truncated,published_on,first_collected_at,last_collected_at)
        VALUES (:key,:url,:title,:body,false,:published,:collected,:collected)
        """)
        .param("key", source.key())
        .param("url", url)
        .param("title", source.title())
        .param("body", body)
        .param("published", source.publishedOn())
        .param("collected", Timestamp.from(collected))
        .update();
    return source;
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }
}
