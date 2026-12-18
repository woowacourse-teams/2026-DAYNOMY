package org.grit.daynomy.portfolio.domain;

import static org.assertj.core.api.Assertions.*;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class PortfolioNewsEventTest {
  private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);
  private static final LocalDate OCCURRED = LocalDate.of(2026, 11, 20);
  private static final String FACT =
      "Acme Corp signed the Aurora battery supply contract on November 20, 2026.";
  private static final String IDENTITY = "signed the Aurora battery supply contract";

  @Test
  void relatedCompaniesMustBeIndependentNamesIncludingKoreanParticles() {
    var event =
        new PortfolioNewsEvent(
            "key",
            "Envisa",
            PortfolioNewsEvent.Kind.CONTRACT,
            TODAY,
            "identity",
            "Envisa signed a five-year supply agreement.",
            null);
    assertThatThrownBy(() -> event.withRelatedCompanies(java.util.List.of("Visa")))
        .hasMessage("INVALID_RELATED_COMPANY");
    var korean =
        new PortfolioNewsEvent(
            "key",
            "Visa",
            PortfolioNewsEvent.Kind.CONTRACT,
            TODAY,
            "identity",
            "Visa가 계약을 발표했고 삼성전자와 공급 계약을 맺었다.",
            null);
    assertThat(korean.withRelatedCompanies(java.util.List.of("Visa", "삼성전자")).relatedCompanies())
        .hasSize(2);
    assertThatThrownBy(() -> korean.withRelatedCompanies(java.util.List.of("삼성")))
        .hasMessage("INVALID_RELATED_COMPANY");
  }

  @Test
  void distinguishesIdentityLengthFromIdentityMismatchAndSubjectMismatch() {
    assertThatThrownBy(
            () -> verify("https://example.com/one", FACT, draft("short", FACT, OCCURRED, null)))
        .hasMessage("INVALID_IDENTITY_LENGTH");
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT,
                    draft("a completely invented identity phrase", FACT, OCCURRED, null)))
        .hasMessage("IDENTITY_NOT_IN_FACT");
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT,
                    new PortfolioNewsEvent.Draft(
                        "Unrelated issuer",
                        PortfolioNewsEvent.Kind.CONTRACT,
                        OCCURRED,
                        IDENTITY,
                        FACT,
                        null)))
        .hasMessage("SUBJECT_NOT_IN_FACT");
  }

  @Test
  void matchingIdentityDateAndSubjectMergeButDifferentContractsDoNot() {
    var first = verify("https://example.com/one", FACT, draft(IDENTITY, FACT, OCCURRED, null));
    var copy = verify("https://media.example.com/two", FACT, draft(IDENTITY, FACT, OCCURRED, null));
    assertThat(first.key()).isEqualTo(copy.key());
    String other = FACT.replace("Aurora", "Borealis");
    var distinct =
        verify(
            "https://example.com/three",
            other,
            draft(IDENTITY.replace("Aurora", "Borealis"), other, OCCURRED, null));
    assertThat(first.key()).isNotEqualTo(distinct.key());
  }

  @Test
  void unknownOccurrenceDoesNotBorrowPublicationDateOrMergeAcrossDocuments() {
    var first = verify("https://example.com/one", FACT, draft(IDENTITY, FACT, null, null));
    var second = verify("https://example.com/two", FACT, draft(IDENTITY, FACT, null, null));
    assertThat(first.occurredOn()).isNull();
    assertThat(first.key()).isNotEqualTo(second.key());
  }

  @Test
  void inventedQuoteDateSubjectAndIdentityAreRejected() {
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT,
                    draft(IDENTITY, FACT.replace("Aurora", "Imaginary"), OCCURRED, null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT,
                    draft(IDENTITY, FACT, OCCURRED.plusDays(1), null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT,
                    new PortfolioNewsEvent.Draft(
                        "Unknown Company",
                        PortfolioNewsEvent.Kind.CONTRACT,
                        OCCURRED,
                        IDENTITY,
                        FACT,
                        null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT,
                    draft("invented event identity not in original", FACT, OCCURRED, null)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void revisionsAndExplicitCorrectionsAreDifferentAndNeverOverwritePriorFacts() {
    var ordinary = verify("https://example.com/one", FACT, draft(IDENTITY, FACT, OCCURRED, null));
    assertThat(ordinary.change(null, false)).isEqualTo(PortfolioNewsEvent.Change.INITIAL);
    assertThat(ordinary.change(null, true)).isEqualTo(PortfolioNewsEvent.Change.ADDITIONAL_SOURCE);
    assertThat(ordinary.change("old-source", true))
        .isEqualTo(PortfolioNewsEvent.Change.SOURCE_REVISION);
    String correction =
        "Correction: Acme Corp signed the Aurora battery supply contract for a revised value.";
    var corrected =
        verify(
            "https://example.com/one",
            FACT + " " + correction,
            draft(IDENTITY, FACT, OCCURRED, correction));
    assertThat(corrected.change("old-source", true))
        .isEqualTo(PortfolioNewsEvent.Change.CORRECTION);
    assertThat(corrected.correctionQuote()).isEqualTo(correction);
    String market = "A market correction affected Acme Corp shares.";
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT + " " + market,
                    draft(IDENTITY, FACT, OCCURRED, market)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one", FACT, draft(IDENTITY, FACT, OCCURRED, correction)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void blankIdentityAndNegatedCorrectionAreRejected() {
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one", FACT, draft(" ".repeat(20), FACT, OCCURRED, null)))
        .isInstanceOf(IllegalArgumentException.class);
    String correction = "No correction: Acme Corp keeps the Aurora battery supply contract value.";
    assertThatThrownBy(
            () ->
                verify(
                    "https://example.com/one",
                    FACT + " " + correction,
                    draft(IDENTITY, FACT, OCCURRED, correction)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void futurePublicationIsRejectedEvenWhenQuoteExists() {
    var source =
        PortfolioNewsCollection.Source.from(
            "https://example.com/one",
            new PortfolioAnalysisSourceDocument("title", FACT, TODAY.plusDays(1)));
    assertThatThrownBy(
            () -> PortfolioNewsEvent.verify(source, draft(IDENTITY, FACT, OCCURRED, null), TODAY))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private PortfolioNewsEvent verify(String url, String body, PortfolioNewsEvent.Draft draft) {
    return PortfolioNewsEvent.verify(
        PortfolioNewsCollection.Source.from(
            url, new PortfolioAnalysisSourceDocument("title", body, OCCURRED.plusDays(1))),
        draft,
        TODAY);
  }

  private PortfolioNewsEvent.Draft draft(
      String identity, String fact, LocalDate date, String correction) {
    return new PortfolioNewsEvent.Draft(
        "Acme Corp", PortfolioNewsEvent.Kind.CONTRACT, date, identity, fact, correction);
  }
}
