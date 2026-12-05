package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.grit.daynomy.portfolio.ai.PortfolioAnalysisDocumentClient;
import org.grit.daynomy.portfolio.ai.PortfolioNewsSearchClient;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.grit.daynomy.portfolio.repository.PortfolioNewsCollectionRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PortfolioNewsCollectionServiceTest {
  private static final Instant NOW = Instant.parse("2026-11-24T23:00:00Z");
  private final PortfolioNewsSearchClient search = mock(PortfolioNewsSearchClient.class);
  private final PortfolioAnalysisDocumentClient documents =
      mock(PortfolioAnalysisDocumentClient.class);
  private final PortfolioNewsCollectionRepository repository =
      mock(PortfolioNewsCollectionRepository.class);
  private final PortfolioNewsCollectionSettings settings =
      new PortfolioNewsCollectionSettings(6, 18, Duration.ofMinutes(2), Duration.ofDays(7));
  private final PortfolioNewsCollectionService service =
      new PortfolioNewsCollectionService(
          search, documents, repository, settings, Clock.fixed(NOW, ZoneOffset.UTC));
  private final PortfolioNewsTarget first = new PortfolioNewsTarget("macro:KR", "한국 경제");
  private final PortfolioNewsTarget second = new PortfolioNewsTarget("asset:1", "삼성전자");

  @org.junit.jupiter.api.BeforeEach
  void successfulPersistence() {
    when(repository.complete(any(), any(), any())).thenReturn(true);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.NullSource
  @org.junit.jupiter.params.provider.ValueSource(strings = {"2026-11-18", "2026-11-26"})
  void unreadablePublicationDateOrOutsideWindowUsesAlternativeArticle(String publication) {
    var old = "https://press.example/old";
    var fresh = "https://other.example/fresh";
    when(repository.claim(anyString(), any(), anyInt())).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any())).thenReturn(List.of(old));
    when(documents.fetchAll(List.of(old)))
        .thenReturn(
            Map.of(
                old,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "old",
                        "body",
                        publication == null ? null : LocalDate.parse(publication)))));
    when(search.searchAlternative(eq(second), any(), eq(List.of(old)), eq(List.of(old))))
        .thenReturn(List.of(fresh));
    when(documents.fetchAll(List.of(fresh)))
        .thenReturn(
            Map.of(
                fresh,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "fresh", "body", LocalDate.of(2026, 11, 25)))));
    var result = service.collect(second);
    assertThat(result.sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(fresh);
    assertThat(result.failureReason()).isEqualTo("SOURCE_UNAVAILABLE");
  }

  @Test
  void expiredInitialReservationDoesNotReturnUnsavedSources() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any())).thenReturn(List.of("https://example.com/story"));
    when(documents.fetchAll(anyList()))
        .thenReturn(
            Map.of(
                "https://example.com/story",
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "body", LocalDate.of(2026, 11, 25)))));
    when(repository.complete(any(), any(), any())).thenReturn(false);
    var result = service.collect(second);
    assertThat(result.sources()).isEmpty();
    assertThat(result.failureReason()).isEqualTo("RESERVATION_EXPIRED");
    verify(repository, times(1)).claim(anyString(), any(), anyInt());
  }

  @Test
  void expiredRecoveryKeepsOnlyPersistedInitialSource() {
    String good = "https://example.com/good",
        bad = "https://example.com/bad",
        replacement = "https://example.com/new";
    when(repository.claim(anyString(), any(), anyInt())).thenReturn(Optional.of(UUID.randomUUID()));
    when(repository.complete(any(), any(), any())).thenReturn(true, false);
    when(search.search(eq(second), any())).thenReturn(List.of(good, bad));
    var document =
        Optional.of(
            new PortfolioAnalysisSourceDocument("title", "body", LocalDate.of(2026, 11, 25)));
    when(documents.fetchAll(List.of(good, bad))).thenReturn(Map.of(good, document));
    when(search.searchAlternative(eq(second), any(), anyList(), anyList()))
        .thenReturn(List.of(replacement));
    when(documents.fetchAll(List.of(replacement))).thenReturn(Map.of(replacement, document));
    assertThat(service.collect(second).sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(good);
  }

  @Test
  void searchWindowDoesNotShiftWhenResponseArrivesAfterMidnight() {
    var clock = mock(Clock.class);
    Instant before = Instant.parse("2026-11-25T14:59:59Z"), after = before.plusSeconds(2);
    when(clock.instant()).thenReturn(before);
    var collector =
        new PortfolioNewsCollectionService(search, documents, repository, settings, clock);
    when(repository.claim(anyString(), any(), anyInt())).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), eq(LocalDate.of(2026, 11, 25))))
        .thenAnswer(
            call -> {
              when(clock.instant()).thenReturn(after);
              return List.of("https://example.com/story");
            });
    when(documents.fetchAll(anyList()))
        .thenReturn(
            Map.of(
                "https://example.com/story",
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "body", LocalDate.of(2026, 11, 19)))));
    assertThat(collector.collect(second).sources()).hasSize(1);
    verify(search).search(eq(second), eq(LocalDate.of(2026, 11, 25)));
    verifyNoMoreInteractions(search);
  }

  @Test
  void evidenceRecoveryKeepsPreviousArticlesExcludedAcrossBothSearches() {
    var target = new PortfolioNewsTarget("evidence:asset:1", "Acme");
    var old = "https://press.example/old";
    var unavailable = "https://press.example/unavailable";
    var fresh = "https://other.example/fresh";
    when(repository.claim(anyString(), eq(NOW), eq(18))).thenReturn(Optional.of(UUID.randomUUID()));
    when(repository.recentSourceUrls(eq("asset:1"), any())).thenReturn(List.of(old));
    when(search.searchForEvidence(eq(target), any(), eq(List.of(old))))
        .thenReturn(List.of(unavailable));
    when(documents.fetchAll(List.of(unavailable))).thenReturn(Map.of());
    when(search.searchForEvidence(
            eq(target), any(), eq(List.of(unavailable)), eq(List.of(old, unavailable))))
        .thenReturn(List.of(fresh));
    when(documents.fetchAll(List.of(fresh)))
        .thenReturn(
            Map.of(
                fresh,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "verified fact", LocalDate.of(2026, 11, 25)))));
    assertThat(service.collect(target).sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(fresh);
    verify(search).searchForEvidence(eq(target), any(), eq(List.of(old)));
    verify(search)
        .searchForEvidence(
            eq(target), any(), eq(List.of(unavailable)), eq(List.of(old, unavailable)));
    verify(search, never()).search(any(), any());
    verifyNoMoreInteractions(search);
  }

  @Test
  void rejectedCandidatesRecoverOnceWithinSeparatelyReservedBudget() {
    UUID initial = UUID.randomUUID(), recovery = UUID.randomUUID();
    var failure = new PortfolioNewsSearchClient.CandidatesRejected(List.of("UNCONSULTED_URL"));
    var url = "https://press.example/verified-story";
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(initial));
    when(repository.claim("recovery:" + second.key(), NOW, 18)).thenReturn(Optional.of(recovery));
    when(search.search(eq(second), any())).thenThrow(failure);
    when(search.searchRejectedCandidates(eq(second), any(), same(failure)))
        .thenReturn(List.of(url));
    when(documents.fetchAll(List.of(url)))
        .thenReturn(
            Map.of(
                url,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "verified body", LocalDate.of(2026, 11, 25)))));
    var result = service.collect(second);
    assertThat(result.status()).isEqualTo(PortfolioNewsCollection.Status.PARTIAL);
    assertThat(result.failureReason()).isEqualTo("NO_USABLE_CANDIDATE");
    assertThat(result.sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(url);
    var order = inOrder(repository, search, documents);
    order.verify(repository).claim(second.key(), NOW, 18);
    order.verify(search).search(eq(second), any());
    order
        .verify(repository)
        .complete(eq(initial), eq(PortfolioNewsCollection.failed("NO_USABLE_CANDIDATE")), eq(NOW));
    order.verify(repository).claim("recovery:" + second.key(), NOW, 18);
    order.verify(search).searchRejectedCandidates(eq(second), any(), same(failure));
    order.verify(documents).fetchAll(List.of(url));
    var saved = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    order.verify(repository).complete(eq(recovery), saved.capture(), eq(NOW));
    assertThat(saved.getValue().status()).isEqualTo(PortfolioNewsCollection.Status.SUCCESS);
    assertThat(saved.getValue().sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(url);
    verifyNoMoreInteractions(search);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"rejected", "empty", "unreadable"})
  void failedCandidateRecoveryPreservesFailureAndNeverStartsThirdSearch(String outcome) {
    when(repository.claim(anyString(), any(), anyInt())).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any()))
        .thenThrow(
            new PortfolioNewsSearchClient.CandidatesRejected(List.of("INVALID_ARTICLE_URL")));
    if (outcome.equals("rejected")) {
      when(search.searchRejectedCandidates(eq(second), any(), any()))
          .thenThrow(new PortfolioNewsSearchClient.CandidatesRejected(List.of("UNCONSULTED_URL")));
    } else {
      when(search.searchRejectedCandidates(eq(second), any(), any()))
          .thenReturn(
              outcome.equals("empty") ? List.of() : List.of("https://press.example/unreadable"));
    }
    assertThat(service.collect(second))
        .isEqualTo(PortfolioNewsCollection.failed("NO_USABLE_CANDIDATE"));
    verify(search, times(1)).searchRejectedCandidates(eq(second), any(), any());
    verify(search, never()).searchAlternative(any(), any(), anyList(), anyList());
    verify(repository, times(2)).claim(anyString(), any(), anyInt());
  }

  @Test
  void exhaustedReservationPreventsCandidateRecovery() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any()))
        .thenThrow(new PortfolioNewsSearchClient.CandidatesRejected(List.of("UNCONSULTED_URL")));
    assertThat(service.collect(second).failureReason()).isEqualTo("NO_USABLE_CANDIDATE");
    verify(search, never()).searchRejectedCandidates(any(), any(), any());
    verifyNoInteractions(documents);
  }

  @Test
  void interruptionAfterCandidateRejectionPreventsRecoveryReservation() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any()))
        .thenAnswer(
            call -> {
              Thread.currentThread().interrupt();
              throw new PortfolioNewsSearchClient.CandidatesRejected(List.of("UNCONSULTED_URL"));
            });
    try {
      assertThat(service.collect(second).failureReason()).isEqualTo("NO_USABLE_CANDIDATE");
      verify(repository, never()).claim(eq("recovery:" + second.key()), any(), anyInt());
      verify(search, never()).searchRejectedCandidates(any(), any(), any());
    } finally {
      Thread.interrupted();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void emptySearchUsesOneReservedRefinedSearchWithoutLooping(boolean found) {
    var fresh = "https://press.example/fresh-story";
    when(repository.claim(anyString(), any(), anyInt())).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any())).thenReturn(List.of());
    when(search.searchForEvidence(eq(second), any(), eq(List.of()), eq(List.of())))
        .thenReturn(found ? List.of(fresh) : List.of());
    if (found) {
      when(documents.fetchAll(List.of(fresh)))
          .thenReturn(
              Map.of(
                  fresh,
                  Optional.of(
                      new PortfolioAnalysisSourceDocument(
                          "title", "verified fact", LocalDate.of(2026, 11, 25)))));
    }
    var result = service.collect(second);
    if (found) {
      assertThat(result.sources())
          .extracting(PortfolioNewsCollection.Source::url)
          .containsExactly(fresh);
    } else {
      assertThat(result.status()).isEqualTo(PortfolioNewsCollection.Status.EMPTY);
      verifyNoInteractions(documents);
    }
    verify(search).search(eq(second), any());
    verify(search).searchForEvidence(eq(second), any(), eq(List.of()), eq(List.of()));
    verify(repository, times(2)).claim(anyString(), any(), anyInt());
    verifyNoMoreInteractions(search);
  }

  @Test
  void emptySearchDoesNotCallAgainWithoutRecoveryReservation() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any())).thenReturn(List.of());
    assertThat(service.collect(second).status()).isEqualTo(PortfolioNewsCollection.Status.EMPTY);
    verify(repository, times(2)).claim(anyString(), any(), anyInt());
    verify(search, never()).searchRejectedCandidates(any(), any(), any());
    verify(search).search(eq(second), any());
    verifyNoMoreInteractions(search);
    verifyNoInteractions(documents);
  }

  @Test
  void failedSourcesTriggerOneSeparatelyReservedRecoveryAndPreserveReadableSources() {
    UUID firstRun = UUID.randomUUID(), recoveryRun = UUID.randomUUID();
    var good = "https://press.example/one";
    var bad = "https://sec.gov/filing";
    var alternative = "https://other.example/story";
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(firstRun));
    when(repository.claim("recovery:" + second.key(), NOW, 18))
        .thenReturn(Optional.of(recoveryRun));
    when(search.search(eq(second), any())).thenReturn(List.of(good, bad));
    when(documents.fetchAll(List.of(good, bad)))
        .thenReturn(
            Map.of(
                good,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "body", LocalDate.of(2026, 11, 25)))));
    when(search.searchAlternative(eq(second), any(), eq(List.of(bad)), eq(List.of(good, bad))))
        .thenReturn(List.of(alternative));
    when(documents.fetchAll(List.of(alternative)))
        .thenReturn(
            Map.of(
                alternative,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "alternative", "body", LocalDate.of(2026, 11, 25)))));
    var result = service.collect(second);
    assertThat(result.sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(good, alternative);
    assertThat(result.status()).isEqualTo(PortfolioNewsCollection.Status.PARTIAL);
    var order = inOrder(repository, search);
    order.verify(repository).claim(second.key(), NOW, 18);
    order.verify(search).search(eq(second), any());
    var initialSaved = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    order.verify(repository).complete(eq(firstRun), initialSaved.capture(), eq(NOW));
    assertThat(initialSaved.getValue().sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(good);
    order.verify(repository).claim("recovery:" + second.key(), NOW, 18);
    order
        .verify(search)
        .searchAlternative(eq(second), any(), eq(List.of(bad)), eq(List.of(good, bad)));
    var recoveredSaved = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    order.verify(repository).complete(eq(recoveryRun), recoveredSaved.capture(), eq(NOW));
    assertThat(recoveredSaved.getValue().status())
        .isEqualTo(PortfolioNewsCollection.Status.SUCCESS);
    assertThat(recoveredSaved.getValue().sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(alternative);
    verify(search, times(1)).searchAlternative(any(), any(), anyList(), anyList());
  }

  @Test
  void failedRecoveryRetainsInitialSourceAndNeverStartsThirdSearch() {
    UUID firstRun = UUID.randomUUID(), recoveryRun = UUID.randomUUID();
    var good = "https://press.example/one";
    var bad = "https://sec.gov/filing";
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(firstRun));
    when(repository.claim("recovery:" + second.key(), NOW, 18))
        .thenReturn(Optional.of(recoveryRun));
    when(search.search(eq(second), any())).thenReturn(List.of(good, bad));
    when(documents.fetchAll(List.of(good, bad)))
        .thenReturn(
            Map.of(
                good,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "body", LocalDate.of(2026, 11, 25)))));
    when(search.searchAlternative(any(), any(), anyList(), anyList()))
        .thenThrow(new IllegalStateException("private error"));
    assertThat(service.collect(second).sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(good);
    verify(repository)
        .complete(eq(recoveryRun), eq(PortfolioNewsCollection.failed("RECOVERY_FAILED")), eq(NOW));
    verify(search, times(1)).searchAlternative(any(), any(), anyList(), anyList());
  }

  @Test
  void optionalRecoveryDatabaseFailureDoesNotDiscardInitialReadableSource() {
    var good = "https://press.example/one";
    var bad = "https://sec.gov/filing";
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(repository.claim("recovery:" + second.key(), NOW, 18))
        .thenThrow(
            new org.springframework.dao.DataAccessResourceFailureException("private db error"));
    when(search.search(eq(second), any())).thenReturn(List.of(good, bad));
    when(documents.fetchAll(List.of(good, bad)))
        .thenReturn(
            Map.of(
                good,
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "body", LocalDate.of(2026, 11, 25)))));
    assertThat(service.collect(second).sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(good);
    verify(search, never()).searchAlternative(any(), any(), anyList(), anyList());
  }

  @Test
  void noRecoveryReservationMeansNoAdditionalSearch() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(repository.claim("recovery:" + second.key(), NOW, 18)).thenReturn(Optional.empty());
    when(search.search(eq(second), any())).thenReturn(List.of("https://sec.gov/filing"));
    assertThat(service.collect(second).status()).isEqualTo(PortfolioNewsCollection.Status.FAILED);
    verify(search, never()).searchAlternative(any(), any(), anyList(), anyList());
  }

  @Test
  void expiredDeadlineDoesNotReserveBudgetOrCallSearch() {
    assertThat(service.collect(second, System.nanoTime()).failureReason())
        .isEqualTo("COLLECTION_TIME_EXHAUSTED");
    verifyNoInteractions(search, documents, repository);
  }

  @Test
  void interruptionAfterInitialFetchPreventsRecoveryReservation() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(UUID.randomUUID()));
    when(search.search(eq(second), any())).thenReturn(List.of("https://sec.gov/filing"));
    when(documents.fetchAll(anyList()))
        .thenAnswer(
            call -> {
              Thread.currentThread().interrupt();
              return Map.of();
            });
    try {
      service.collect(second);
      verify(repository, never()).claim(eq("recovery:" + second.key()), any(), anyInt());
      verify(search, never()).searchAlternative(any(), any(), anyList(), anyList());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void targetedRecoveryHonorsReservationAndReturnsReadableSourcesOnly() {
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.empty());
    assertThat(service.collect(second).failureReason()).isEqualTo("COLLECTION_NOT_RESERVED");
    verifyNoInteractions(search, documents);
    var run = UUID.randomUUID();
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(run));
    var good = "https://example.com/story-one";
    var bad = "https://example.com/story-two";
    when(search.search(eq(second), any())).thenReturn(List.of(good, bad));
    when(documents.fetchAll(List.of(good, bad)))
        .thenReturn(
            Map.of(
                good,
                Optional.of(
                    new org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument(
                        "title", "verified body", LocalDate.of(2026, 11, 25))),
                bad,
                Optional.empty()));
    var result = service.collect(second);
    assertThat(result.status()).isEqualTo(PortfolioNewsCollection.Status.PARTIAL);
    assertThat(result.sources())
        .extracting(PortfolioNewsCollection.Source::url)
        .containsExactly(good);
    verify(repository).complete(run, result, NOW);
    verify(repository, never()).targets(anyInt());
  }

  @Test
  void reservesBeforeSearchContinuesAfterFailureAndKeepsFailureDistinctFromEmpty() {
    UUID one = UUID.randomUUID(), two = UUID.randomUUID();
    when(repository.targets(6)).thenReturn(List.of(first, second));
    when(repository.claim(first.key(), NOW, 18)).thenReturn(Optional.of(one));
    when(repository.claim(second.key(), NOW, 18)).thenReturn(Optional.of(two));
    when(search.search(first, LocalDate.of(2026, 11, 25)))
        .thenThrow(new IllegalStateException("private response"));
    when(search.search(second, LocalDate.of(2026, 11, 25))).thenReturn(List.of());
    service.collect();
    var results = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    verify(repository, times(2)).complete(any(), results.capture(), eq(NOW));
    assertThat(results.getAllValues())
        .extracting(PortfolioNewsCollection::status)
        .containsExactly(
            PortfolioNewsCollection.Status.FAILED, PortfolioNewsCollection.Status.EMPTY);
    var order = inOrder(repository, search);
    order.verify(repository).claim(first.key(), NOW, 18);
    order.verify(search).search(first, LocalDate.of(2026, 11, 25));
    verifyNoInteractions(documents);
    verify(search, never()).searchRejectedCandidates(any(), any(), any());
    verify(repository, never()).claim(eq("recovery:" + first.key()), any(), anyInt());
    verify(repository).deleteExpired(NOW.minus(Duration.ofDays(7)));
  }

  @Test
  void exhaustedOrConcurrentReservationsNeverCallExternalServices() {
    when(repository.targets(6)).thenReturn(List.of(first));
    when(repository.claim(first.key(), NOW, 18)).thenReturn(Optional.empty());
    service.collect();
    verifyNoInteractions(search, documents);
    verify(repository, never()).complete(any(), any(), any());
  }

  @Test
  void storesPartialCollectionWithoutDiscardingReadableSource() {
    UUID id = UUID.randomUUID();
    when(repository.targets(6)).thenReturn(List.of(first));
    when(repository.claim(first.key(), NOW, 18)).thenReturn(Optional.of(id));
    var urls = List.of("https://example.com/1", "https://example.com/2");
    when(search.search(eq(first), any())).thenReturn(urls);
    when(documents.fetchAll(urls))
        .thenReturn(
            Map.of(
                urls.getFirst(),
                Optional.of(
                    new PortfolioAnalysisSourceDocument(
                        "title", "body", LocalDate.of(2026, 11, 25))),
                urls.getLast(),
                Optional.empty()));
    service.collect();
    var result = ArgumentCaptor.forClass(PortfolioNewsCollection.class);
    verify(repository).complete(eq(id), result.capture(), eq(NOW));
    assertThat(result.getValue().status()).isEqualTo(PortfolioNewsCollection.Status.PARTIAL);
    assertThat(result.getValue().sources()).hasSize(1);
  }

  @Test
  void interruptedWorkerDoesNotStartSearch() {
    when(repository.targets(6)).thenReturn(List.of(first));
    try {
      Thread.currentThread().interrupt();
      service.collect();
      verifyNoInteractions(search, documents);
      verify(repository, never()).claim(any(), any(), anyInt());
    } finally {
      Thread.interrupted();
    }
  }
}
