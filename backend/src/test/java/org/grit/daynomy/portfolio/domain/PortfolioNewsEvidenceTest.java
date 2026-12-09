package org.grit.daynomy.portfolio.domain;

import static org.assertj.core.api.Assertions.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PortfolioNewsEvidenceTest {
  private static final LocalDate TODAY = LocalDate.of(2026, 11, 26);
  private static final Instant NOW = Instant.parse("2026-11-26T00:00:00Z");

  @Test
  void separatesRequestedAssetsFromSharedMacroAndPreservesMissingAssets() {
    var selection =
        select(
            List.of(
                row(1L, "asset", TODAY, TODAY),
                row(3L, "other", TODAY, TODAY),
                row(null, "macro", TODAY, TODAY)));
    assertThat(selection.assets().keySet()).containsExactly(1L, 2L);
    assertThat(selection.assets().get(1L).events())
        .extracting(PortfolioNewsEvidence.Event::key)
        .containsExactly("asset");
    assertThat(selection.assets().get(2L).events()).isEmpty();
    assertThat(selection.macro().events())
        .extracting(PortfolioNewsEvidence.Event::key)
        .containsExactly("macro");
    assertThatThrownBy(() -> selection.assets().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void collectionTimeNeverMakesOldOrUndatedNewsFreshAndWindowIsInclusive() {
    var selection =
        select(
            List.of(
                row(1L, "old", TODAY.minusDays(7), TODAY),
                row(1L, "boundary", TODAY.minusDays(6), TODAY),
                row(1L, "unknown", null, null),
                row(1L, "future-occurrence", TODAY.plusDays(1), TODAY),
                row(1L, "future-publication", TODAY, TODAY.plusDays(1))));
    assertThat(selection.assets().get(1L).events())
        .extracting(PortfolioNewsEvidence.Event::key)
        .containsExactly("boundary");
    assertThat(selection.assets().get(1L).undatedSources()).isTrue();
  }

  @Test
  void publicationFallbackDoesNotInventOccurrenceDate() {
    var event =
        select(List.of(row(1L, "publication", null, TODAY))).assets().get(1L).events().getFirst();
    assertThat(event.occurredOn()).isNull();
    assertThat(event.sources().getFirst().dateBasis())
        .isEqualTo(PortfolioNewsEvidence.DateBasis.PUBLICATION);
  }

  @Test
  void explicitCorrectionMayRefreshOldEventButOrdinaryRevisionDoesNot() {
    var old = row(1L, "correction", TODAY.minusDays(30), TODAY);
    var correction =
        withSource(
            old,
            "corrected",
            "revised fact",
            "Correction: revised fact",
            PortfolioNewsEvent.Change.CORRECTION,
            false,
            false);
    var revision =
        withSource(
            row(1L, "revision", TODAY.minusDays(30), TODAY),
            "revision",
            "new paragraph",
            null,
            PortfolioNewsEvent.Change.SOURCE_REVISION,
            false,
            false);
    var event = select(List.of(correction, revision)).assets().get(1L).events().getFirst();
    assertThat(event.key()).isEqualTo("correction");
    assertThat(event.occurredOn()).isEqualTo(TODAY.minusDays(30));
    assertThat(event.relevantOn()).isEqualTo(TODAY);
    assertThat(event.sources().getFirst().dateBasis())
        .isEqualTo(PortfolioNewsEvidence.DateBasis.CORRECTION_PUBLICATION);
  }

  @Test
  void pendingNewSnapshotExcludesStaleFactWithoutDroppingOtherAssets() {
    var old =
        withSource(
            row(1L, "old", TODAY, TODAY),
            "old",
            "old fact",
            null,
            PortfolioNewsEvent.Change.INITIAL,
            true,
            true);
    var result = select(List.of(old, row(2L, "valid", TODAY, TODAY)));
    assertThat(result.assets().get(1L).events()).isEmpty();
    assertThat(result.assets().get(1L).pendingSourceUpdates()).isTrue();
    assertThat(result.assets().get(2L).events()).hasSize(1);
  }

  @Test
  void keepsCorrectionAndDifferingClaimButCollapsesIdenticalReprints() {
    var event = row(1L, "event", TODAY, TODAY);
    var one =
        withSource(event, "a", "same fact", null, PortfolioNewsEvent.Change.INITIAL, false, false);
    var copy =
        withSource(
            event,
            "b",
            "same   fact",
            null,
            PortfolioNewsEvent.Change.ADDITIONAL_SOURCE,
            false,
            false);
    var correction =
        withSource(
            event,
            "c",
            "different fact",
            "Correction: different fact",
            PortfolioNewsEvent.Change.CORRECTION,
            false,
            false);
    var sources =
        select(List.of(copy, one, correction)).assets().get(1L).events().getFirst().sources();
    assertThat(sources).hasSize(2);
    assertThat(sources.getFirst().correctionQuote()).isNotNull();
    assertThat(sources)
        .extracting(PortfolioNewsEvidence.Source::sourceKey)
        .containsExactly("c", "a");
  }

  @Test
  void eventAndSourceLimitsAreStableRegardlessOfDatabaseRowOrder() {
    var rows = new ArrayList<PortfolioNewsEvidence.Candidate>();
    for (int i = 0; i < 9; i++) {
      rows.add(row(1L, "event-" + i, TODAY, TODAY));
      rows.add(row(null, "macro-" + i, TODAY, TODAY));
    }
    var first = select(rows);
    Collections.reverse(rows);
    assertThat(select(rows)).isEqualTo(first);
    assertThat(first.assets().get(1L).events()).hasSize(5);
    assertThat(first.macro().events()).hasSize(3);
  }

  private PortfolioNewsEvidence select(List<PortfolioNewsEvidence.Candidate> rows) {
    return PortfolioNewsEvidence.select(List.of(1L, 2L), rows, TODAY);
  }

  private PortfolioNewsEvidence.Candidate row(
      Long asset, String key, LocalDate occurred, LocalDate published) {
    return new PortfolioNewsEvidence.Candidate(
        asset,
        key,
        "subject",
        asset == null ? PortfolioNewsEvent.Kind.MACRO : PortfolioNewsEvent.Kind.EARNINGS,
        occurred,
        new PortfolioNewsEvidence.Source(
            key,
            "https://example.com/" + key,
            "title",
            published,
            "fact " + key,
            null,
            PortfolioNewsEvent.Change.INITIAL,
            null,
            NOW,
            false,
            null),
        false,
        false);
  }

  private PortfolioNewsEvidence.Candidate withSource(
      PortfolioNewsEvidence.Candidate row,
      String source,
      String fact,
      String correction,
      PortfolioNewsEvent.Change change,
      boolean superseded,
      boolean pending) {
    return new PortfolioNewsEvidence.Candidate(
        row.assetId(),
        row.eventKey(),
        row.subject(),
        row.kind(),
        row.occurredOn(),
        new PortfolioNewsEvidence.Source(
            source,
            "https://example.com/" + source,
            "title",
            row.source().publishedOn(),
            fact,
            correction,
            change,
            null,
            NOW,
            false,
            null),
        superseded,
        pending);
  }
}
