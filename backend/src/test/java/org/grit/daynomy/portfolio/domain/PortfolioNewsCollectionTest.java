package org.grit.daynomy.portfolio.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PortfolioNewsCollectionTest {
  private final PortfolioAnalysisSourceDocument document =
      new PortfolioAnalysisSourceDocument("제목", "확인한 원문", null);

  @Test
  void distinguishesNoCandidatesFromUnreadableCandidatesAndPartialCollection() {
    assertThat(PortfolioNewsCollection.collected(List.of(), Map.of()).status())
        .isEqualTo(PortfolioNewsCollection.Status.EMPTY);
    var failed = PortfolioNewsCollection.collected(List.of("https://example.com/1"), Map.of());
    assertThat(failed.status()).isEqualTo(PortfolioNewsCollection.Status.FAILED);
    assertThat(failed.failureReason()).isEqualTo("SOURCE_UNAVAILABLE");
    var partial =
        PortfolioNewsCollection.collected(
            List.of("https://example.com/1", "https://example.com/2"),
            Map.of("https://example.com/1", Optional.of(document)));
    assertThat(partial.status()).isEqualTo(PortfolioNewsCollection.Status.PARTIAL);
    assertThat(partial.candidateCount()).isEqualTo(2);
    assertThat(partial.sources()).hasSize(1);
    assertThat(partial.sources().getFirst().publishedOn()).isNull();
    assertThat(
            PortfolioNewsCollection.collected(
                    List.of("https://example.com/1", "https://example.com/1"),
                    Map.of("https://example.com/1", Optional.of(document)))
                .status())
        .isEqualTo(PortfolioNewsCollection.Status.SUCCESS);
  }

  @Test
  void identifiesRevisedDocumentsAndMarksTruncationWithoutInventingDates() {
    var original =
        PortfolioNewsCollection.Source.from("https://example.com/1?utm_source=test", document);
    assertThat(original.key())
        .isEqualTo(PortfolioNewsCollection.Source.from("https://example.com/1", document).key());
    assertThat(original.key())
        .isNotEqualTo(
            PortfolioNewsCollection.Source.from(
                    "https://example.com/1",
                    new PortfolioAnalysisSourceDocument("제목", "정정된 원문", null))
                .key());
    assertThat(original.key())
        .isNotEqualTo(
            PortfolioNewsCollection.Source.from(
                    "https://example.com/1",
                    new PortfolioAnalysisSourceDocument("제목", "확인한 원문", LocalDate.of(2026, 11, 25)))
                .key());
    var longDocument =
        PortfolioNewsCollection.Source.from(
            "https://example.com/1",
            new PortfolioAnalysisSourceDocument("제목", "a".repeat(19_999) + "😀end", null));
    assertThat(longDocument.body()).hasSize(19_999);
    assertThat(longDocument.bodyTruncated()).isTrue();
    assertThat(original.bodyTruncated()).isFalse();
  }
}
