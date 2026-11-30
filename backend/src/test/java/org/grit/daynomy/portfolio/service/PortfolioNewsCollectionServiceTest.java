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
    order.verify(repository).complete(eq(firstRun), any(), eq(NOW));
    order.verify(repository).claim("recovery:" + second.key(), NOW, 18);
    order
        .verify(search)
        .searchAlternative(eq(second), any(), eq(List.of(bad)), eq(List.of(good, bad)));
    order.verify(repository).complete(eq(recoveryRun), any(), eq(NOW));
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
            Map.of(good, Optional.of(new PortfolioAnalysisSourceDocument("title", "body", null))));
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
            Map.of(good, Optional.of(new PortfolioAnalysisSourceDocument("title", "body", null))));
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
                Optional.of(new PortfolioAnalysisSourceDocument("title", "body", null)),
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
