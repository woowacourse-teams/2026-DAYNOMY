package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.external.ExternalErrorCode;
import org.grit.daynomy.portfolio.ai.PortfolioNewsEventExtractor;
import org.grit.daynomy.portfolio.config.PortfolioNewsCollectionSettings;
import org.grit.daynomy.portfolio.domain.PortfolioAnalysisSourceDocument;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.repository.PortfolioNewsEventRepository;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class PortfolioNewsEventServiceTest {
  private static final Instant NOW = Instant.parse("2026-11-25T00:00:00Z");
  private final PortfolioNewsEventExtractor extractor = mock(PortfolioNewsEventExtractor.class);
  private final PortfolioNewsEventRepository repository = mock(PortfolioNewsEventRepository.class);
  private final PortfolioNewsCollectionSettings settings =
      new PortfolioNewsCollectionSettings(6, 18, Duration.ofMinutes(2), Duration.ofDays(7));

  @Test
  void persistenceFailureKeepsSavedEventsAndContinuesWithLaterSources() {
    var one = source("https://example.com/one");
    var two = source("https://example.com/two");
    var three = source("https://example.com/three");
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    var third = UUID.randomUUID();
    var event =
        new org.grit.daynomy.portfolio.domain.PortfolioNewsEvent(
            "event",
            "Acme",
            org.grit.daynomy.portfolio.domain.PortfolioNewsEvent.Kind.CONTRACT,
            null,
            "identity",
            "fact",
            null);
    when(extractor.version()).thenReturn("v1");
    when(repository.claim(anyString(), eq("v1"), eq(NOW), eq(18)))
        .thenReturn(Optional.of(first), Optional.of(second), Optional.of(third));
    when(extractor.extract(any(), any())).thenReturn(List.of(event));
    when(repository.complete(eq(first), any(), anyString(), anyList(), any())).thenReturn(true);
    when(repository.complete(eq(second), any(), anyString(), anyList(), any()))
        .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"));
    when(repository.complete(eq(third), any(), anyString(), anyList(), any())).thenReturn(true);
    doThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"))
        .when(repository)
        .fail(eq(second), anyString(), any());
    assertThat(
            service(true)
                .processSources(
                    List.of(one, two, three), System.nanoTime() + Duration.ofMinutes(2).toNanos()))
        .containsExactly(event, event);
    verify(repository).complete(eq(third), eq(three), anyString(), anyList(), any());
  }

  @Test
  void persistsTheSafeValidationReasonInsteadOfCollapsingItIntoGenericFailure() {
    var source = source("https://example.com/one");
    var id = UUID.randomUUID();
    var failure = mock(PortfolioNewsEventExtractor.ExtractionFailure.class);
    when(failure.reason()).thenReturn("INVALID_QUOTE_REFERENCE");
    when(extractor.version()).thenReturn("v2");
    when(repository.claim(source.key(), "v2", NOW, 18)).thenReturn(Optional.of(id));
    when(extractor.extract(eq(source), any())).thenThrow(failure);
    assertThat(
            service(true)
                .processSources(
                    List.of(source), System.nanoTime() + Duration.ofMinutes(1).toNanos()))
        .isEmpty();
    verify(repository).fail(id, "INVALID_QUOTE_REFERENCE", NOW);
    verify(repository, never()).complete(any(), any(), anyString(), anyList(), any());
  }

  @Test
  void disabledExtractionDoesNotReadDatabaseOrCallAi() {
    service(false).processPending();
    verifyNoInteractions(repository, extractor);
  }

  @Test
  void recordsValidationFailureSeparatelyFromEmptyAndRestoresLoggingContext() {
    var one = source("https://example.com/one");
    var two = source("https://example.com/two");
    var id1 = UUID.randomUUID();
    var id2 = UUID.randomUUID();
    when(extractor.version()).thenReturn("v1");
    when(repository.pending("v1", NOW, 6)).thenReturn(List.of(one, two));
    when(repository.claim(one.key(), "v1", NOW, 18)).thenReturn(Optional.of(id1));
    when(repository.claim(two.key(), "v1", NOW, 18)).thenReturn(Optional.of(id2));
    when(extractor.extract(eq(one), any()))
        .thenThrow(new BusinessException(ExternalErrorCode.AI_PORTFOLIO_ANALYSIS_FAILED));
    when(extractor.extract(eq(two), any()))
        .thenAnswer(
            invocation -> {
              assertThat(MDC.get("eventExtractionId")).isEqualTo(id2.toString());
              return List.of();
            });
    MDC.put("eventExtractionId", "outer");
    try {
      service(true).processPending();
      verify(repository).fail(id1, "INVALID_EVENT_RESPONSE", NOW);
      verify(repository).complete(id2, two, "v1", List.of(), NOW);
      verify(repository, never()).complete(eq(id1), any(), anyString(), anyList(), any());
      assertThat(MDC.get("eventExtractionId")).isEqualTo("outer");
    } finally {
      MDC.remove("eventExtractionId");
    }
  }

  @Test
  void noReservationMeansNoExternalCall() {
    var source = source("https://example.com/one");
    when(extractor.version()).thenReturn("v1");
    when(repository.pending("v1", NOW, 6)).thenReturn(List.of(source));
    when(repository.claim(source.key(), "v1", NOW, 18)).thenReturn(Optional.empty());
    service(true).processPending();
    verify(extractor, never()).extract(any(), any());
  }

  @Test
  void schedulerProcessesExistingSourcesEvenIfNewCollectionFails() {
    var collection = mock(PortfolioNewsCollectionService.class);
    var events = mock(PortfolioNewsEventService.class);
    doThrow(new IllegalStateException("private-provider-error")).when(collection).collect();
    var identities = mock(PortfolioAssetIdentityService.class);
    new PortfolioNewsCollectionScheduler(collection, events, identities).collect();
    verify(identities).resolve();
    verify(events).processPending();
  }

  @Test
  void recoveryStopsBeforeAnotherExtractionWhenTimeBudgetIsInsufficient() {
    var one = source("https://example.com/story");
    assertThat(service(true).processSources(List.of(one), System.nanoTime())).isEmpty();
    verify(repository, never()).claim(anyString(), anyString(), any(), anyInt());
    verify(extractor, never()).extract(any(), any());
  }

  @Test
  void recoveryReturnsOnlyEventsWhoseValidatedExtractionWasSaved() {
    var one = source("https://example.com/one");
    var two = source("https://example.com/two");
    var id1 = UUID.randomUUID();
    var id2 = UUID.randomUUID();
    var event =
        new org.grit.daynomy.portfolio.domain.PortfolioNewsEvent(
            "key",
            "Acme",
            org.grit.daynomy.portfolio.domain.PortfolioNewsEvent.Kind.EARNINGS,
            null,
            "identity",
            "fact",
            null);
    when(extractor.version()).thenReturn("v1");
    when(repository.claim(one.key(), "v1", NOW, 18)).thenReturn(Optional.of(id1));
    when(repository.claim(two.key(), "v1", NOW, 18)).thenReturn(Optional.of(id2));
    when(extractor.extract(eq(one), any()))
        .thenThrow(new IllegalArgumentException("invalid quote"));
    when(extractor.extract(eq(two), any())).thenReturn(List.of(event));
    when(repository.complete(id2, two, "v1", List.of(event), NOW)).thenReturn(true);
    assertThat(
            service(true)
                .processSources(
                    List.of(one, two), System.nanoTime() + Duration.ofMinutes(1).toNanos()))
        .containsExactly(event);
    verify(repository).fail(id1, "EXTRACTION_FAILED", NOW);
    verify(repository, never()).pending(anyString(), any(), anyInt());
  }

  private PortfolioNewsEventService service(boolean enabled) {
    return new PortfolioNewsEventService(
        extractor, repository, settings, enabled, 6, 18, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private PortfolioNewsCollection.Source source(String url) {
    return PortfolioNewsCollection.Source.from(
        url,
        new PortfolioAnalysisSourceDocument("title", "original body", LocalDate.of(2026, 11, 20)));
  }
}
