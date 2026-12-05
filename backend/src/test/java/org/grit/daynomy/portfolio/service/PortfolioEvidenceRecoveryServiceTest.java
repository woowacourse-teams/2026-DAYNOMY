package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisTarget;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.PortfolioAssetIdentityRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PortfolioEvidenceRecoveryServiceTest {
  private final PortfolioNewsCollectionService collections =
      mock(PortfolioNewsCollectionService.class);
  private final PortfolioNewsEventService events = mock(PortfolioNewsEventService.class);
  private final PortfolioAssetIdentityRepository identities =
      mock(PortfolioAssetIdentityRepository.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-11-26T00:00:00Z"), ZoneOffset.UTC);

  @Test
  void requestRecoveryAlsoLinksRelatedCompaniesWhenActorDoesNotMatchAnAsset() {
    when(identities.assets()).thenReturn(List.of(asset(1), asset(2)));
    when(collections.collect(any(), anyLong()))
        .thenReturn(
            new PortfolioNewsCollection(
                PortfolioNewsCollection.Status.SUCCESS, 1, List.of(source("one")), null));
    var extracted = event("Trade committee");
    when(events.processSources(anyList(), anyLong())).thenReturn(List.of(extracted));
    var first =
        new PortfolioAssetIdentityRepository.Subject(
            extracted.key(), "Acme1", "REGULATION", "source", "v9");
    var second =
        new PortfolioAssetIdentityRepository.Subject(
            extracted.key(), "Acme2", "REGULATION", "source", "v9");
    when(identities.relatedCompanies(extracted.key())).thenReturn(List.of(first, second));
    assertThat(service(true, true).recover(List.of(target(1L, false, false)))).isEqualTo(1L);
    verify(identities).record(first, new PortfolioAssetIdentity.Match(1L, "NAME"), clock.instant());
    verify(identities)
        .record(second, new PortfolioAssetIdentity.Match(2L, "NAME"), clock.instant());
  }

  @Test
  void disabledOrUnresolvedTargetsNeverSearch() {
    assertThat(service(false, true).recover(List.of(target(1L, false, false)))).isNull();
    assertThat(service(true, false).recover(List.of(target(1L, false, false)))).isNull();
    assertThat(
            service(true, true)
                .recover(List.of(target(null, false, false), target(1L, true, false))))
        .isNull();
    verifyNoInteractions(collections, events, identities);
  }

  @Test
  void onlyOneMissingAssetIsSearchedAndAtMostTwoSourcesAreExtracted() {
    when(identities.assets()).thenReturn(List.of(asset(1), asset(2)));
    var sources = List.of(source("one"), source("two"), source("three"));
    when(collections.collect(any(), anyLong()))
        .thenReturn(
            new PortfolioNewsCollection(PortfolioNewsCollection.Status.SUCCESS, 3, sources, null));
    var matching = event("Acme1");
    var unknown = event("Unknown issuer");
    when(events.processSources(anyList(), anyLong())).thenReturn(List.of(matching, unknown));
    assertThat(
            service(true, true)
                .recover(List.of(target(1L, false, false), target(2L, false, false))))
        .isEqualTo(1L);
    var query = ArgumentCaptor.forClass(PortfolioNewsTarget.class);
    verify(collections).collect(query.capture(), anyLong());
    assertThat(query.getValue().key()).isEqualTo("evidence:asset:1");
    assertThat(query.getValue().query()).contains("Acme1", "주요 사건 및 정정");
    verify(events).processSources(eq(sources.subList(0, 2)), anyLong());
    verify(identities)
        .record(
            eq(new PortfolioAssetIdentityRepository.Subject(matching.key(), "Acme1", "EARNINGS")),
            eq(new PortfolioAssetIdentity.Match(1L, "NAME")),
            eq(clock.instant()));
    verify(identities)
        .record(
            eq(
                new PortfolioAssetIdentityRepository.Subject(
                    unknown.key(), "Unknown issuer", "EARNINGS")),
            eq(new PortfolioAssetIdentity.Match(null, "UNMATCHED")),
            eq(clock.instant()));
    verifyNoMoreInteractions(collections);
  }

  @Test
  void skipsUnreservedAssetAndUsesTheSameDeadlineForNextMissingAsset() {
    when(identities.assets()).thenReturn(List.of(asset(1), asset(2), asset(3)));
    when(collections.collect(any(), anyLong()))
        .thenReturn(
            PortfolioNewsCollection.failed("COLLECTION_NOT_RESERVED"),
            new PortfolioNewsCollection(
                PortfolioNewsCollection.Status.SUCCESS, 1, List.of(source("fresh")), null));
    assertThat(
            service(true, true)
                .recover(
                    List.of(
                        target(1L, false, false),
                        target(2L, false, false),
                        target(3L, false, false))))
        .isEqualTo(2L);
    var queries = ArgumentCaptor.forClass(PortfolioNewsTarget.class);
    var deadlines = ArgumentCaptor.forClass(Long.class);
    verify(collections, times(2)).collect(queries.capture(), deadlines.capture());
    assertThat(queries.getAllValues())
        .extracting(PortfolioNewsTarget::key)
        .containsExactly("evidence:asset:1", "evidence:asset:2");
    assertThat(deadlines.getAllValues()).containsOnly(deadlines.getAllValues().getFirst());
    verify(events).processSources(eq(List.of(source("fresh"))), anyLong());
  }

  @Test
  void doesNotExtractWhenAllCandidatesAreUnreserved() {
    when(identities.assets()).thenReturn(List.of(asset(1), asset(2)));
    when(collections.collect(any(), anyLong()))
        .thenReturn(PortfolioNewsCollection.failed("COLLECTION_NOT_RESERVED"));
    assertThat(
            service(true, true)
                .recover(List.of(target(1L, false, false), target(2L, false, false))))
        .isNull();
    verify(events, never()).processSources(any(), anyLong());
  }

  @Test
  void doesNotStartAnotherAssetSearchAfterReservedCollectionFails() {
    when(identities.assets()).thenReturn(List.of(asset(1), asset(2)));
    when(collections.collect(any(), anyLong()))
        .thenReturn(PortfolioNewsCollection.failed("COLLECTION_FAILED"));
    assertThat(
            service(true, true)
                .recover(List.of(target(1L, false, false), target(2L, false, false))))
        .isEqualTo(1L);
    verify(collections).collect(any(), anyLong());
  }

  @Test
  void pendingRevisionIsEligibleEvenWithAnotherVerifiedEventAndFailureDoesNotEscape() {
    when(identities.assets()).thenReturn(List.of(asset(1)));
    when(collections.collect(any(), anyLong()))
        .thenThrow(new IllegalStateException("private-provider-response"));
    assertThat(service(true, true).recover(List.of(target(1L, true, true)))).isEqualTo(1L);
    verifyNoInteractions(events);
  }

  @Test
  void interruptedRequestDoesNotStartRecovery() {
    Thread.currentThread().interrupt();
    try {
      assertThat(service(true, true).recover(List.of(target(1L, false, false)))).isNull();
      verifyNoInteractions(collections, events, identities);
    } finally {
      Thread.interrupted();
    }
  }

  private PortfolioEvidenceRecoveryService service(boolean enabled, boolean eventsEnabled) {
    return new PortfolioEvidenceRecoveryService(
        collections, events, identities, clock, enabled, eventsEnabled);
  }

  private PortfolioAssetIdentity asset(long id) {
    return new PortfolioAssetIdentity(id, "Acme" + id, null, "AC" + id, "NASDAQ", List.of());
  }

  private PortfolioNewsCollection.Source source(String name) {
    return new PortfolioNewsCollection.Source(
        name, "https://example.com/" + name, "title", "body", false, LocalDate.of(2026, 11, 26));
  }

  private PortfolioNewsEvent event(String subject) {
    return new PortfolioNewsEvent(
        subject, subject, PortfolioNewsEvent.Kind.EARNINGS, null, "identity", "fact", null);
  }

  private PortfolioAnalysisTarget target(Long id, boolean enough, boolean pending) {
    var event =
        new PortfolioNewsEvidence.Event(
            "event",
            "Acme",
            PortfolioNewsEvent.Kind.EARNINGS,
            null,
            LocalDate.of(2026, 11, 26),
            List.of());
    var direct =
        new PortfolioNewsEvidence.Group(enough ? List.of(event) : List.of(), pending, false);
    var empty = new PortfolioNewsEvidence.Group(List.of(), false, false);
    return new PortfolioAnalysisTarget(
        "Acme" + id,
        new PortfolioGroundedAnalysisInput(
            id,
            id == null ? "UNMATCHED" : "NAME",
            LocalDate.of(2026, 11, 26),
            direct,
            empty,
            PortfolioAnalysisPriceContext.unavailable(
                PortfolioAnalysisPriceContext.Status.UNAVAILABLE)));
  }
}
