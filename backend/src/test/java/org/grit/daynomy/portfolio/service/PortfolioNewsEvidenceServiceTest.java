package org.grit.daynomy.portfolio.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.grit.daynomy.portfolio.ai.PortfolioNewsEventExtractor;
import org.grit.daynomy.portfolio.domain.*;
import org.grit.daynomy.portfolio.repository.PortfolioNewsEventRepository;
import org.junit.jupiter.api.Test;

class PortfolioNewsEvidenceServiceTest {
  private final PortfolioNewsEventRepository repository = mock(PortfolioNewsEventRepository.class);
  private final PortfolioNewsEventExtractor extractor = mock(PortfolioNewsEventExtractor.class);
  private final Instant now = Instant.parse("2026-11-25T15:00:00Z");
  private final PortfolioNewsEvidenceService service =
      new PortfolioNewsEvidenceService(repository, extractor, Clock.fixed(now, ZoneOffset.UTC));

  @Test
  void emptyOrInvalidTargetsNeverReadNewsOrCallAi() {
    assertThat(service.select(List.of()).assets()).isEmpty();
    assertThatThrownBy(() -> service.select(List.of(0L)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.select(Arrays.asList(1L, null)))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(repository, extractor);
  }

  @Test
  void usesKoreanDateAndCurrentExtractionVersionWithoutInvokingAi() {
    when(extractor.version()).thenReturn("current-version");
    var today = LocalDate.of(2026, 11, 26);
    var row =
        new PortfolioNewsEvidence.Candidate(
            1L,
            "event",
            "subject",
            PortfolioNewsEvent.Kind.EARNINGS,
            today,
            new PortfolioNewsEvidence.Source(
                "source",
                "https://example.com/a",
                "title",
                today,
                "fact",
                null,
                PortfolioNewsEvent.Change.INITIAL,
                null,
                now,
                false,
                null),
            false,
            false);
    when(repository.evidenceForAssets(List.of(1L), "current-version", now))
        .thenReturn(List.of(row));
    assertThat(service.select(List.of(1L, 1L)).assets().get(1L).events()).hasSize(1);
    verify(extractor).version();
    verifyNoMoreInteractions(extractor);
  }
}
