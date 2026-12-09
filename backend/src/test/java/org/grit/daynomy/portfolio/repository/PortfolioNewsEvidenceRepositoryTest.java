package org.grit.daynomy.portfolio.repository;

import static org.assertj.core.api.Assertions.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.grit.daynomy.asset.domain.Asset;
import org.grit.daynomy.asset.domain.StockMarket;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
  PortfolioAssetIdentityRepository.class,
  PortfolioNewsCollectionRepository.class,
  PortfolioNewsEventRepository.class
})
class PortfolioNewsEvidenceRepositoryTest extends SharedDatabaseTest {
  private static final Instant NOW = Instant.parse("2026-11-26T00:00:00Z");
  private static final LocalDate TODAY = LocalDate.of(2026, 11, 26);
  @Autowired PortfolioNewsEventRepository repository;
  @Autowired PortfolioAssetIdentityRepository identities;
  @Autowired TestEntityManager em;
  @Autowired JdbcClient jdbc;

  @Autowired PortfolioNewsCollectionRepository collections;

  @Test
  void identityOnlySnapshotCannotSupersedeVerifiedNews() {
    long asset = asset("ONE");
    String url = "https://example.com/article";
    publish(source(url, "verified fact", NOW), "event", asset, "NAME", "v1", null, NOW);
    var identity = source(url, "identity page", NOW.plusSeconds(1));
    jdbc.sql("UPDATE portfolio_news_sources SET eligible_for_events=false WHERE source_key=:key")
        .param("key", identity.key())
        .update();
    var rows = repository.evidenceForAssets(List.of(asset), "v1", NOW.plusSeconds(2));
    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().superseded()).isFalse();
    assertThat(rows.getFirst().pendingSourceUpdate()).isFalse();
  }

  @Test
  void historicalCutoffUsesReobservationBeforeCutoffEvenAfterAnotherCollection() {
    long asset = asset("ONE");
    String url = "https://example.com/article";
    var original = source(url, "original fact", NOW);
    publish(original, "original", asset, "NAME", "v1", null, NOW);
    publish(
        source(url, "changed fact", NOW.plusSeconds(1)),
        "changed",
        asset,
        "NAME",
        "v1",
        null,
        NOW.plusSeconds(1));
    var result =
        PortfolioNewsCollection.collected(
            List.of(url),
            Map.of(
                url,
                Optional.of(new PortfolioAnalysisSourceDocument("title", "original fact", TODAY))));
    for (int seconds : List.of(2, 4)) {
      var at = NOW.plusSeconds(seconds);
      var run = collections.claim("asset:repeat" + seconds, at, 18).orElseThrow();
      assertThat(collections.complete(run, result, at)).isTrue();
    }
    var rows = repository.evidenceForAssets(List.of(asset), "v1", NOW.plusSeconds(3));
    assertThat(
            PortfolioNewsEvidence.select(List.of(asset), rows, TODAY).assets().get(asset).events())
        .extracting(PortfolioNewsEvidence.Event::key)
        .containsExactly("original");
  }

  @Test
  void returnsOnlyRequestedAssetsSharedMacroAndCurrentSuccessfulExtraction() {
    long first = asset("ONE"), other = asset("TWO");
    publish(source("https://example.com/one", "one", NOW), "one", first, "NAME", "v1", null, NOW);
    publish(
        source("https://example.com/other", "other", NOW), "other", other, "NAME", "v1", null, NOW);
    publish(
        source("https://example.com/macro", "macro", NOW), "macro", null, "MACRO", "v1", null, NOW);
    publish(
        source("https://example.com/unmatched", "unmatched", NOW),
        "unmatched",
        null,
        "UNMATCHED",
        "v1",
        null,
        NOW);
    publish(
        source("https://example.com/ambiguous", "ambiguous", NOW),
        "ambiguous",
        null,
        "AMBIGUOUS",
        "v1",
        null,
        NOW);
    publish(
        source("https://example.com/version", "version", NOW),
        "version",
        first,
        "NAME",
        "v2",
        null,
        NOW);
    assertThat(repository.evidenceForAssets(List.of(first), "v1", NOW))
        .extracting(PortfolioNewsEvidence.Candidate::eventKey)
        .containsExactly("macro", "one");
    assertThat(repository.evidenceForAssets(List.of(), "v1", NOW)).isEmpty();
  }

  @Test
  void newUnverifiedSnapshotBlocksOldFactAndCompletedEmptySnapshotDoesNotResurrectIt() {
    long asset = asset("ONE");
    String url = "https://example.com/article";
    publish(source(url, "old fact", NOW), "event", asset, "NAME", "v1", null, NOW);
    var latest = source(url, "updated original", NOW.plusSeconds(1));
    var pending = repository.evidenceForAssets(List.of(asset), "v1", NOW.plusSeconds(2));
    assertThat(pending).hasSize(1);
    assertThat(pending.getFirst().superseded()).isTrue();
    assertThat(pending.getFirst().pendingSourceUpdate()).isTrue();
    assertThat(
            PortfolioNewsEvidence.select(List.of(asset), pending, TODAY)
                .assets()
                .get(asset)
                .events())
        .isEmpty();
    var extraction = repository.claim(latest.key(), "v1", NOW.plusSeconds(3), 18).orElseThrow();
    repository.complete(extraction, latest, "v1", List.of(), NOW.plusSeconds(3));
    var completed = repository.evidenceForAssets(List.of(asset), "v1", NOW.plusSeconds(4));
    assertThat(completed.getFirst().superseded()).isTrue();
    assertThat(completed.getFirst().pendingSourceUpdate()).isFalse();
    assertThat(
            PortfolioNewsEvidence.select(List.of(asset), completed, TODAY)
                .assets()
                .get(asset)
                .events())
        .isEmpty();
  }

  @Test
  void selectsLatestCorrectionAndRetainsExplicitSourceLineage() {
    long asset = asset("ONE");
    String url = "https://example.com/article";
    var old = source(url, "old fact", NOW);
    publish(old, "event", asset, "NAME", "v1", null, NOW);
    var latest = source(url, "new fact", NOW.plusSeconds(1));
    publish(latest, "event", asset, "NAME", "v1", "Correction: new fact", NOW.plusSeconds(1));
    var selection =
        PortfolioNewsEvidence.select(
            List.of(asset),
            repository.evidenceForAssets(List.of(asset), "v1", NOW.plusSeconds(2)),
            TODAY);
    var proof = selection.assets().get(asset).events().getFirst().sources().getFirst();
    assertThat(proof.sourceKey()).isEqualTo(latest.key());
    assertThat(proof.previousSourceKey()).isEqualTo(old.key());
    assertThat(proof.correctionQuote()).isEqualTo("Correction: new fact");
    assertThat(proof.dateBasis()).isEqualTo(PortfolioNewsEvidence.DateBasis.CORRECTION_PUBLICATION);
    assertThat(selection.assets().get(asset).pendingSourceUpdates()).isFalse();
  }

  @Test
  void cutoffDoesNotExposeLaterSnapshotOrIncompleteExtraction() {
    long asset = asset("ONE");
    var first = source("https://example.com/article", "old fact", NOW);
    publish(first, "event", asset, "NAME", "v1", null, NOW);
    source("https://example.com/article", "future snapshot", NOW.plusSeconds(60));
    assertThat(repository.evidenceForAssets(List.of(asset), "v1", NOW).getFirst().superseded())
        .isFalse();
    jdbc.sql("UPDATE portfolio_news_event_extractions SET completed_at=:later")
        .param("later", Timestamp.from(NOW.plusSeconds(1)))
        .update();
    assertThat(repository.evidenceForAssets(List.of(asset), "v1", NOW)).isEmpty();
  }

  @Test
  void sameTimestampDifferentSnapshotsAreNotArbitrarilySelected() {
    long asset = asset("ONE");
    String url = "https://example.com/article";
    publish(source(url, "first fact", NOW), "first", asset, "NAME", "v1", null, NOW);
    publish(source(url, "second fact", NOW), "second", asset, "NAME", "v1", null, NOW);
    var rows = repository.evidenceForAssets(List.of(asset), "v1", NOW);
    assertThat(rows).hasSize(2).allMatch(PortfolioNewsEvidence.Candidate::superseded);
    assertThat(
            PortfolioNewsEvidence.select(List.of(asset), rows, TODAY).assets().get(asset).events())
        .isEmpty();
  }

  @Test
  void revertedOriginalUsesLastConfirmationRatherThanFirstCollectionTime() {
    long asset = asset("ONE");
    String url = "https://example.com/article";
    var original = source(url, "original fact", NOW);
    publish(original, "original", asset, "NAME", "v1", null, NOW);
    publish(
        source(url, "changed fact", NOW.plusSeconds(1)),
        "changed",
        asset,
        "NAME",
        "v1",
        null,
        NOW.plusSeconds(1));
    jdbc.sql("UPDATE portfolio_news_sources SET last_collected_at=:at WHERE source_key=:key")
        .param("at", Timestamp.from(NOW.plusSeconds(2)))
        .param("key", original.key())
        .update();
    var rows = repository.evidenceForAssets(List.of(asset), "v1", NOW.plusSeconds(3));
    var selection = PortfolioNewsEvidence.select(List.of(asset), rows, TODAY);
    assertThat(selection.assets().get(asset).events())
        .extracting(PortfolioNewsEvidence.Event::key)
        .containsExactly("original");
    // 재확인 시각은 본문 버전 선택에만 사용하며 뉴스 날짜를 갱신하지 않는다.
    var stale = PortfolioNewsEvidence.select(List.of(asset), rows, TODAY.plusDays(7));
    assertThat(stale.assets().get(asset).events()).isEmpty();
  }

  private long asset(String code) {
    var asset = em.persist(Asset.listedStock(code, code, StockMarket.NASDAQ, null, TODAY));
    em.flush();
    return asset.getId();
  }

  private PortfolioNewsCollection.Source source(String url, String body, Instant at) {
    var source =
        PortfolioNewsCollection.Source.from(
            url, new PortfolioAnalysisSourceDocument("title", body, TODAY));
    jdbc.sql(
            """
      INSERT INTO portfolio_news_sources(source_key,url,title,body,body_truncated,published_on,first_collected_at,last_collected_at)
      VALUES (:key,:url,'title',:body,false,:date,:at,:at)
      """)
        .param("key", source.key())
        .param("url", url)
        .param("body", body)
        .param("date", TODAY)
        .param("at", Timestamp.from(at))
        .update();
    return source;
  }

  private void publish(
      PortfolioNewsCollection.Source source,
      String eventKey,
      Long asset,
      String match,
      String version,
      String correction,
      Instant at) {
    var kind =
        match.equals("MACRO") ? PortfolioNewsEvent.Kind.MACRO : PortfolioNewsEvent.Kind.EARNINGS;
    var event =
        new PortfolioNewsEvent(
            eventKey, "subject", kind, TODAY, "identity", source.body(), correction);
    var extraction = repository.claim(source.key(), version, at, 18).orElseThrow();
    repository.complete(extraction, source, version, List.of(event), at);
    identities.record(
        new PortfolioAssetIdentityRepository.Subject(eventKey, "subject", kind.name()),
        new PortfolioAssetIdentity.Match(asset, match),
        at);
  }
}
