package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.grit.daynomy.portfolio.ai.*;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PortfolioAssetIdentityServiceTest {
  private static final Instant NOW = Instant.parse("2026-11-25T00:00:00Z");
  private final PortfolioAssetIdentityRepository identities =
      mock(PortfolioAssetIdentityRepository.class);
  private final PortfolioNewsCollectionRepository collections =
      mock(PortfolioNewsCollectionRepository.class);
  private final PortfolioNewsSearchClient search = mock(PortfolioNewsSearchClient.class);
  private final PortfolioAnalysisDocumentClient documents =
      mock(PortfolioAnalysisDocumentClient.class);
  private final PortfolioAssetIdentity asset =
      new PortfolioAssetIdentity(1, "NVIDIA Corporation", null, "NVDA", "NASDAQ", List.of());
  private final PortfolioAssetIdentityRepository.Subject subject =
      new PortfolioAssetIdentityRepository.Subject("event", "엔비디아", "EARNINGS");

  private PortfolioAssetIdentityService service(boolean enabled) {
    return new PortfolioAssetIdentityService(
        identities,
        collections,
        search,
        documents,
        new PortfolioNewsCollectionSettings(6, 18, Duration.ofMinutes(2), Duration.ofDays(7)),
        enabled,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private void pending() {
    when(identities.assets()).thenReturn(List.of(asset));
    when(identities.pending()).thenReturn(List.of(subject));
    when(identities.candidates("event")).thenReturn(List.of(1L));
  }

  @Test
  void aliasRecoveryNewsRejectsUndatedStaleAndFutureArticlesButKeepsRecentArticle() {
    pending();
    var aliasRun = UUID.randomUUID();
    var newsRun = UUID.randomUUID();
    when(collections.claim(anyString(), eq(NOW), eq(18)))
        .thenReturn(Optional.of(aliasRun), Optional.of(newsRun));
    when(identities.assets())
        .thenReturn(
            List.of(asset),
            List.of(
                new PortfolioAssetIdentity(
                    1, asset.name(), null, "NVDA", "NASDAQ", List.of("엔비디아"))));
    String identity = "https://example.com/identity";
    when(search.searchIdentity(any(), any())).thenReturn(List.of(identity));
    when(documents.fetchAll(List.of(identity)))
        .thenReturn(
            Map.of(
                identity,
                Optional.of(
                    new PortfolioAnalysisSourceDocument("title", "엔비디아(NASDAQ: NVDA)", null))));
    when(identities.saveAlias(
            eq(aliasRun), eq(asset), eq("엔비디아"), eq(identity), anyString(), eq(NOW)))
        .thenReturn(true);
    var urls =
        List.of(
            "https://example.com/recent",
            "https://example.com/undated",
            "https://example.com/stale",
            "https://example.com/future");
    var today = LocalDate.of(2026, 11, 25);
    when(search.search(any(), eq(today))).thenReturn(urls);
    var fetched = new LinkedHashMap<String, Optional<PortfolioAnalysisSourceDocument>>();
    fetched.put(
        urls.get(0),
        Optional.of(
            new PortfolioAnalysisSourceDocument("title", "recent news", today.minusDays(6))));
    fetched.put(
        urls.get(1),
        Optional.of(new PortfolioAnalysisSourceDocument("title", "undated news", null)));
    fetched.put(
        urls.get(2),
        Optional.of(
            new PortfolioAnalysisSourceDocument("title", "stale news", today.minusDays(7))));
    fetched.put(
        urls.get(3),
        Optional.of(
            new PortfolioAnalysisSourceDocument("title", "future news", today.plusDays(1))));
    when(documents.fetchAll(urls)).thenReturn(fetched);
    service(true).resolve();
    var saved = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    verify(collections).complete(eq(newsRun), saved.capture(), eq(NOW));
    assertThat(saved.getValue().sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(urls.getFirst());
    assertThat(saved.getValue().status()).isEqualTo(PortfolioNewsCollection.Status.PARTIAL);
    verify(identities)
        .saveAlias(eq(aliasRun), eq(asset), eq("엔비디아"), eq(identity), anyString(), eq(NOW));
  }

  @Test
  void organizationActorAndMultipleCompaniesAreMatchedSeparatelyWithoutSubstringGuessing() {
    var other = new PortfolioAssetIdentity(2, "Beta", null, "BETA", "NASDAQ", List.of());
    var actor =
        new PortfolioAssetIdentityRepository.Subject("event", "Trade committee", "REGULATION");
    var company =
        new PortfolioAssetIdentityRepository.Subject(
            "event", asset.name(), "REGULATION", "source", "v9");
    var second =
        new PortfolioAssetIdentityRepository.Subject("event", "Beta", "REGULATION", "source", "v9");
    var unknown =
        new PortfolioAssetIdentityRepository.Subject(
            "event", "Beta subsidiary", "REGULATION", "source", "v9");
    when(identities.assets()).thenReturn(List.of(asset, other));
    when(identities.pending()).thenReturn(List.of(actor, company, second, unknown));
    service(true).resolve();
    verify(identities).record(actor, new PortfolioAssetIdentity.Match(null, "UNMATCHED"), NOW);
    verify(identities).record(company, new PortfolioAssetIdentity.Match(1L, "NAME"), NOW);
    verify(identities).record(second, new PortfolioAssetIdentity.Match(2L, "NAME"), NOW);
    verify(identities).record(unknown, new PortfolioAssetIdentity.Match(null, "UNMATCHED"), NOW);
    verifyNoInteractions(search, documents);
  }

  @Test
  void disabledDoesNotReadOrCallExternalServices() {
    service(false).resolve();
    verifyNoInteractions(identities, collections, search, documents);
  }

  @Test
  void registeredNameAndMacroNeedNoSearch() {
    when(identities.assets()).thenReturn(List.of(asset));
    var named =
        new PortfolioAssetIdentityRepository.Subject("named", "NVIDIA Corporation", "EARNINGS");
    var macro = new PortfolioAssetIdentityRepository.Subject("macro", "Federal Reserve", "MACRO");
    when(identities.pending()).thenReturn(List.of(named, macro));
    service(true).resolve();
    verify(identities).record(named, new PortfolioAssetIdentity.Match(1L, "NAME"), NOW);
    verify(identities).record(macro, new PortfolioAssetIdentity.Match(null, "MACRO"), NOW);
    verifyNoInteractions(search, documents, collections);
  }

  @Test
  void noClaimOrAmbiguousCandidatesNeverCallSearch() {
    pending();
    service(true).resolve();
    verifyNoInteractions(search);
    when(identities.candidates("event")).thenReturn(List.of());
    service(true).resolve();
    verifyNoInteractions(search);
  }

  @Test
  void verifiedAliasIsReusedAndNewsRecoverySharesTwoCallBudget() {
    pending();
    var run = UUID.randomUUID();
    var news = UUID.randomUUID();
    when(collections.claim(anyString(), eq(NOW), eq(18)))
        .thenReturn(Optional.of(run), Optional.of(news));
    String url = "https://example.com/identity";
    when(search.searchIdentity(any(), any())).thenReturn(List.of(url));
    when(documents.fetchAll(List.of(url)))
        .thenReturn(
            Map.of(
                url,
                Optional.of(
                    new PortfolioAnalysisSourceDocument("title", "엔비디아(NASDAQ: NVDA)", null))));
    when(identities.saveAlias(eq(run), eq(asset), eq("엔비디아"), eq(url), anyString(), eq(NOW)))
        .thenReturn(true);
    when(identities.assets())
        .thenReturn(
            List.of(asset),
            List.of(
                new PortfolioAssetIdentity(
                    1, asset.name(), null, "NVDA", "NASDAQ", List.of("엔비디아"))));
    when(search.search(any(), any())).thenReturn(List.of());
    service(true).resolve();
    verify(search, times(1)).searchIdentity(any(), any());
    verify(search, times(1)).search(any(), any());
    verify(identities).record(subject, new PortfolioAssetIdentity.Match(1L, "ALIAS"), NOW);
    var order = inOrder(collections, identities);
    order.verify(collections).complete(eq(run), any(), eq(NOW));
    order
        .verify(identities)
        .saveAlias(eq(run), eq(asset), eq("엔비디아"), eq(url), anyString(), eq(NOW));
  }

  @Test
  void originalMismatchIsNotAnAliasAndDoesNotBecomeVerified() {
    pending();
    var run = UUID.randomUUID();
    when(collections.claim(anyString(), eq(NOW), eq(18))).thenReturn(Optional.of(run));
    String url = "https://example.com/mismatch";
    when(search.searchIdentity(any(), any())).thenReturn(List.of(url));
    when(documents.fetchAll(List.of(url)))
        .thenReturn(
            Map.of(
                url,
                Optional.of(
                    new PortfolioAnalysisSourceDocument("title", "엔비디아(NYSE: OTHER)", null))));
    service(true).resolve();
    var result = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    verify(collections).complete(eq(run), result.capture(), eq(NOW));
    assertThat(result.getValue().failureReason()).isEqualTo("IDENTITY_UNVERIFIED");
    verify(identities, never()).saveAlias(any(), any(), any(), any(), any(), any());
    verify(search, never()).search(any(), any());
    verify(identities).record(subject, new PortfolioAssetIdentity.Match(null, "UNMATCHED"), NOW);
  }

  @Test
  void failedSearchCountsAndDoesNotAbortOtherEvents() {
    pending();
    var second = new PortfolioAssetIdentityRepository.Subject("second", "other alias", "EARNINGS");
    var third = new PortfolioAssetIdentityRepository.Subject("third", "third alias", "EARNINGS");
    when(identities.pending()).thenReturn(List.of(subject, second, third));
    when(identities.candidates(anyString())).thenReturn(List.of(1L));
    when(collections.claim(anyString(), eq(NOW), eq(18)))
        .thenAnswer(i -> Optional.of(UUID.randomUUID()));
    when(search.searchIdentity(any(), any())).thenThrow(new IllegalStateException("failure"));
    service(true).resolve();
    verify(search, times(2)).searchIdentity(any(), any());
    verify(collections, times(2))
        .complete(any(), argThat(r -> "IDENTITY_SEARCH_FAILED".equals(r.failureReason())), eq(NOW));
    verify(identities).record(third, new PortfolioAssetIdentity.Match(null, "UNMATCHED"), NOW);
  }
}
