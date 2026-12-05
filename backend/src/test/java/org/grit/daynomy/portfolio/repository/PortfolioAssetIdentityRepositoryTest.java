package org.grit.daynomy.portfolio.repository;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.grit.daynomy.asset.domain.Asset;
import org.grit.daynomy.asset.domain.StockMarket;
import org.grit.daynomy.member.domain.Member;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
class PortfolioAssetIdentityRepositoryTest extends SharedDatabaseTest {
  private static final Instant NOW = Instant.parse("2026-11-25T00:00:00Z");
  @Autowired PortfolioAssetIdentityRepository identities;
  @Autowired PortfolioNewsCollectionRepository collections;
  @Autowired PortfolioNewsEventRepository events;
  @Autowired TestEntityManager em;
  @Autowired JdbcClient jdbc;

  @Test
  void koreanNameAndVerifiedAliasEnrichSharedSearchWithoutChangingAsset() {
    var asset = asset("NVIDIA Corporation", "NVDA");
    asset.synchronizeKoreanName("엔비디아");
    hold(asset);
    em.flush();
    assertThat(
            collections.targets(6).stream()
                .filter(t -> t.key().startsWith("asset:"))
                .findFirst()
                .orElseThrow()
                .query())
        .contains("NVIDIA Corporation", "엔비디아", "NVDA", "NASDAQ");
    var result = source("https://example.com/identity");
    var run = collections.claim("alias:one", NOW, 18).orElseThrow();
    collections.complete(run, result, NOW);
    var identity = identities.assets().getFirst();
    assertThat(
            identities.saveAlias(
                run,
                identity,
                "NVIDIA",
                result.sources().getFirst().url(),
                "nvidia(nasdaq: nvda)",
                NOW))
        .isTrue();
    assertThat(
            identities.saveAlias(
                run,
                identity,
                "nvidia",
                result.sources().getFirst().url(),
                "nvidia(nasdaq: nvda)",
                NOW))
        .isTrue();
    assertThat(jdbc.sql("SELECT count(*) FROM portfolio_asset_aliases").query(Long.class).single())
        .isEqualTo(1);
    assertThat(identities.assets().getFirst().aliases()).containsExactly("NVIDIA");
    assertThat(
            collections.targets(6).stream()
                .filter(t -> t.key().startsWith("asset:"))
                .findFirst()
                .orElseThrow()
                .query())
        .contains(" / NVIDIA");
    assertThat(asset.getName()).isEqualTo("NVIDIA Corporation");
  }

  @Test
  void incompleteSearchAndCollidingRegisteredNamesCannotCreateAliases() {
    var asset = asset("NVIDIA Corporation", "NVDA");
    em.flush();
    var identity = identities.assets().getFirst();
    var result = source("https://example.com/identity");
    var run = collections.claim("alias:one", NOW, 18).orElseThrow();
    assertThat(
            identities.saveAlias(
                run, identity, "NVIDIA", result.sources().getFirst().url(), "quote", NOW))
        .isFalse();
    collections.complete(run, result, NOW);
    asset("N VIDIA", "OTHER");
    em.flush();
    assertThat(
            identities.saveAlias(
                run, identity, "NVIDIA", result.sources().getFirst().url(), "quote", NOW))
        .isFalse();
    assertThat(
            identities.saveAlias(
                run, identity, "unique alias", "https://example.com/not-consulted", "quote", NOW))
        .isFalse();
    assertThat(jdbc.sql("SELECT count(*) FROM portfolio_asset_aliases").query(Long.class).single())
        .isZero();
  }

  @Test
  void additionalSearchesShareDailyBudgetAndNameCooldownAcrossMidnight() {
    for (int i = 0; i < 6; i++) {
      var run = collections.claim("alias:" + i, NOW.plusSeconds(i), 18).orElseThrow();
      collections.complete(
          run, PortfolioNewsCollection.failed("IDENTITY_SEARCH_FAILED"), NOW.plusSeconds(i));
    }
    assertThat(collections.claim("alias:seventh", NOW.plusSeconds(10), 18)).isEmpty();
    // 별칭 검색 한도 소진 후에도 총 한도 내 일반 검색은 허용한다.
    var regular = collections.claim("asset:1", NOW.plusSeconds(10), 18).orElseThrow();
    collections.complete(
        regular, PortfolioNewsCollection.failed("COLLECTION_FAILED"), NOW.plusSeconds(10));
    assertThat(collections.claim("asset:2", NOW.plusSeconds(20), 7)).isEmpty();
    assertThat(collections.claim("alias:0", NOW.plusSeconds(15 * 3600), 18)).isEmpty();
    var next = collections.claim("alias:0", NOW.plusSeconds(24 * 3600 + 1), 18).orElseThrow();
    collections.complete(
        next,
        PortfolioNewsCollection.failed("IDENTITY_SEARCH_FAILED"),
        NOW.plusSeconds(24 * 3600 + 1));
  }

  @ParameterizedTest
  @ValueSource(strings = {"recovery:asset:", "evidence:asset:", "recovery:evidence:asset:"})
  void recoveredSourceRetainsAssetCandidateProvenanceWithoutAutoMatchingIt(String prefix) {
    var asset = asset("NVIDIA Corporation", "NVDA");
    hold(asset);
    em.flush();
    var result = source("https://press.example/recovered-event");
    var run = collections.claim(prefix + asset.getId(), NOW, 18).orElseThrow();
    collections.complete(run, result, NOW);
    var source = result.sources().getFirst();
    var extraction = events.claim(source.key(), "v1", NOW, 18).orElseThrow();
    var event =
        new PortfolioNewsEvent(
            "recovered-event",
            "Unverified alias",
            PortfolioNewsEvent.Kind.EARNINGS,
            null,
            "identity",
            "fact",
            null);
    events.complete(extraction, source, "v1", List.of(event), NOW);
    assertThat(identities.candidates(event.key())).containsExactly(asset.getId());
    assertThat(PortfolioAssetIdentity.match(event.subject(), identities.assets()).assetId())
        .isNull();
  }

  @Test
  void linksByIdButSearchProvenanceOnlySuppliesCandidatesAndExpiredEventsCascade() {
    var asset = asset("NVIDIA Corporation", "NVDA");
    hold(asset);
    em.flush();
    var result = source("https://example.com/event");
    var run = collections.claim("asset:" + asset.getId(), NOW, 18).orElseThrow();
    collections.complete(run, result, NOW);
    var source = result.sources().getFirst();
    var extraction = events.claim(source.key(), "v1", NOW, 18).orElseThrow();
    var event =
        new PortfolioNewsEvent(
            "event",
            "NVIDIA Corporation",
            PortfolioNewsEvent.Kind.EARNINGS,
            null,
            "identity",
            "fact",
            null);
    events.complete(extraction, source, "v1", List.of(event), NOW);
    var subject = identities.pending().getFirst();
    assertThat(identities.candidates(subject.eventKey())).containsExactly(asset.getId());
    identities.record(subject, new PortfolioAssetIdentity.Match(null, "UNMATCHED"), NOW);
    assertThat(
            jdbc.sql("SELECT count(*) FROM portfolio_event_asset_matches WHERE asset_id IS NULL")
                .query(Long.class)
                .single())
        .isEqualTo(1);
    identities.record(
        subject,
        PortfolioAssetIdentity.match(subject.subject(), identities.assets()),
        NOW.plusSeconds(1));
    assertThat(
            jdbc.sql("SELECT asset_id FROM portfolio_event_asset_matches")
                .query(Long.class)
                .single())
        .isEqualTo(asset.getId());
    jdbc.sql("DELETE FROM portfolio_news_events WHERE event_key='event'").update();
    assertThat(
            jdbc.sql("SELECT count(*) FROM portfolio_event_asset_matches")
                .query(Long.class)
                .single())
        .isZero();
  }

  @Test
  void identityDocumentsAreNotNewsUntilIndependentlyCollectedAsNews() {
    var result = source("https://example.com/identity");
    var run = collections.claim("alias:identity", NOW, 18).orElseThrow();
    collections.complete(run, result, NOW);
    assertThat(events.pending("v1", NOW, 10)).isEmpty();
    assertThat(events.claim(result.sources().getFirst().key(), "v1", NOW, 18)).isEmpty();
    var news = collections.claim("alias:identity:news", NOW.plusSeconds(1), 18).orElseThrow();
    collections.complete(news, result, NOW.plusSeconds(1));
    assertThat(events.pending("v1", NOW.plusSeconds(1), 10)).hasSize(1);
    var repeat = collections.claim("alias:other", NOW.plusSeconds(2), 18).orElseThrow();
    collections.complete(repeat, result, NOW.plusSeconds(2));
    assertThat(events.pending("v1", NOW.plusSeconds(2), 10)).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"Acme,Beta", "가나다전자,라마바이오", "ABC 반도체,Delta Inc."})
  void oneEventLinksMultipleCompaniesWithoutChangingActorOrCrossingEvidenceVersions(String names) {
    String[] pair = names.split(",");
    var first = asset(pair[0], "FIRST");
    var second = asset(pair[1], "SECOND");
    var unrelated = asset("Unrelated", "OTHER");
    em.flush();
    String body = pair[0] + " and " + pair[1] + " signed a joint battery supply contract.";
    String url = "https://example.com/joint";
    var result =
        PortfolioNewsCollection.collected(
            List.of(url),
            Map.of(
                url,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", body, LocalDate.of(2026, 11, 25)))));
    var run = collections.claim("asset:" + first.getId(), NOW, 18).orElseThrow();
    collections.complete(run, result, NOW);
    var source = result.sources().getFirst();
    var claim = events.claim(source.key(), "v9", NOW, 18).orElseThrow();
    var event =
        PortfolioNewsEvent.verify(
                source,
                new PortfolioNewsEvent.Draft(
                    pair[0] + " and " + pair[1],
                    PortfolioNewsEvent.Kind.CONTRACT,
                    null,
                    "signed a joint battery supply contract",
                    body,
                    null),
                LocalDate.of(2026, 11, 25))
            .withRelatedCompanies(List.of(pair));
    assertThat(events.complete(claim, source, "v9", List.of(event), NOW)).isTrue();
    for (var subject : identities.pending()) {
      identities.record(
          subject, PortfolioAssetIdentity.match(subject.subject(), identities.assets()), NOW);
    }
    var subject =
        new PortfolioAssetIdentityRepository.Subject(event.key(), event.subject(), "CONTRACT");
    identities.record(subject, new PortfolioAssetIdentity.Match(first.getId(), "ALIAS"), NOW);
    identities.record(
        subject, new PortfolioAssetIdentity.Match(null, "UNMATCHED"), NOW.plusSeconds(1));
    assertThat(
            jdbc.sql("SELECT asset_id FROM portfolio_event_asset_matches WHERE event_key=:key")
                .param("key", event.key())
                .query(Long.class)
                .single())
        .isEqualTo(first.getId());
    for (var name : pair) {
      identities.record(
          new PortfolioAssetIdentityRepository.Subject(
              event.key(), name, "CONTRACT", source.key(), "v9"),
          new PortfolioAssetIdentity.Match(null, "UNMATCHED"),
          NOW.plusSeconds(1));
    }
    var evidence =
        events.evidenceForAssets(
            List.of(first.getId(), second.getId(), unrelated.getId()), "v9", NOW);
    assertThat(evidence)
        .extracting(PortfolioNewsEvidence.Candidate::assetId)
        .containsExactlyInAnyOrder(first.getId(), second.getId());
    assertThat(evidence)
        .extracting(PortfolioNewsEvidence.Candidate::subject)
        .containsOnly(pair[0] + " and " + pair[1]);
    assertThat(events.evidenceForAssets(List.of(first.getId()), "old-version", NOW)).isEmpty();
    assertThat(identities.relatedCompanies(event.key())).hasSize(2);
    jdbc.sql("DELETE FROM portfolio_news_event_evidence WHERE event_key=:key")
        .param("key", event.key())
        .update();
    assertThat(identities.relatedCompanies(event.key())).isEmpty();
  }

  private Asset asset(String name, String code) {
    return em.persist(
        Asset.listedStock(name, code, StockMarket.NASDAQ, null, LocalDate.of(2026, 11, 25)));
  }

  private PortfolioNewsCollection source(String url) {
    return PortfolioNewsCollection.collected(
        List.of(url),
        Map.of(
            url,
            Optional.of(
                new PortfolioAnalysisSourceDocument(
                    "title", "NVIDIA(NASDAQ: NVDA) released earnings.", null))));
  }

  private void hold(Asset asset) {
    var key = UUID.randomUUID().toString();
    var member =
        em.persist(
            Member.createGoogleMember(key, key + "@example.invalid", key.substring(0, 12), null));
    var portfolio = em.persist(Portfolio.create(member));
    em.persist(new PortfolioHolding(portfolio, asset, 1L, new BigDecimal("100")));
  }
}
