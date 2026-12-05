package org.grit.daynomy.portfolio.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 원문 대조를 통과한 사건 후보. 인용문 일치가 사건의 진위 전체를 보증하지는 않는다. */
public record PortfolioNewsEvent(
    String key,
    String subject,
    Kind kind,
    LocalDate occurredOn,
    String identityQuote,
    String factQuote,
    String correctionQuote,
    List<String> relatedCompanies) {
  public PortfolioNewsEvent {
    relatedCompanies = List.copyOf(relatedCompanies);
  }

  public PortfolioNewsEvent(
      String key,
      String subject,
      Kind kind,
      LocalDate occurredOn,
      String identityQuote,
      String factQuote,
      String correctionQuote) {
    this(key, subject, kind, occurredOn, identityQuote, factQuote, correctionQuote, List.of());
  }

  public PortfolioNewsEvent withRelatedCompanies(List<String> names) {
    if (names == null
        || names.size() > 5
        || names.stream()
            .anyMatch(
                name ->
                    name == null
                        || name.strip().length() < 2
                        || name.length() > 200
                        || !containsCompany(factQuote, name)))
      throw invalid("INVALID_RELATED_COMPANY");
    return new PortfolioNewsEvent(
        key,
        subject,
        kind,
        occurredOn,
        identityQuote,
        factQuote,
        correctionQuote,
        names.stream().map(String::strip).distinct().toList());
  }

  public enum Kind {
    EARNINGS,
    CONTRACT,
    PRODUCT,
    REGULATION,
    POLICY,
    MACRO,
    GOVERNANCE,
    OTHER
  }

  public enum Change {
    INITIAL,
    ADDITIONAL_SOURCE,
    SOURCE_REVISION,
    CORRECTION
  }

  public record Draft(
      String subject,
      Kind kind,
      LocalDate occurredOn,
      String identityQuote,
      String factQuote,
      String correctionQuote) {}

  private static final Pattern CORRECTION =
      Pattern.compile(
          "(?i)^\\s*(정정\\s*[:：]|정정합니다|정정\\s*보도|바로잡습니다|correction\\s*:|corrected\\s*:|we (?:have )?corrected|this (?:article|release) (?:has been|was) corrected)");

  public static PortfolioNewsEvent verify(
      PortfolioNewsCollection.Source source, Draft draft, LocalDate today) {
    if (draft.subject() == null
        || draft.subject().strip().length() < 2
        || draft.subject().length() > 200) throw invalid("INVALID_SUBJECT");
    if (draft.kind() == null) throw invalid("INVALID_EVENT_KIND");
    if (draft.factQuote() == null
        || draft.factQuote().length() < 20
        || draft.factQuote().length() > 1200) throw invalid("INVALID_FACT_QUOTE");
    if (draft.identityQuote() == null
        || normalize(draft.identityQuote()).length() < 20
        || draft.identityQuote().length() > 300) throw invalid("INVALID_IDENTITY_LENGTH");
    if (!normalize(draft.factQuote()).contains(normalize(draft.identityQuote())))
      throw invalid("IDENTITY_NOT_IN_FACT");
    if (!normalize(draft.factQuote()).contains(normalize(draft.subject())))
      throw invalid("SUBJECT_NOT_IN_FACT");
    if ((source.publishedOn() != null && source.publishedOn().isAfter(today))
        || (draft.occurredOn() != null && draft.occurredOn().isAfter(today)))
      throw invalid("INVALID_EVENT_DATE");
    var document =
        new PortfolioAnalysisSourceDocument(source.title(), source.body(), source.publishedOn());
    String rejection =
        document.rejectionReason(
            draft.factQuote(), source.publishedOn(), draft.occurredOn(), draft.factQuote());
    if (rejection != null) throw invalid(rejection);
    if (draft.correctionQuote() != null) {
      if (draft.correctionQuote().length() > 1200
          || !CORRECTION.matcher(draft.correctionQuote()).find()
          || !normalize(draft.correctionQuote()).contains(normalize(draft.subject()))
          || !normalize(draft.correctionQuote()).contains(normalize(draft.identityQuote()))
          || document.rejectionReason(
                  draft.correctionQuote(), source.publishedOn(), null, draft.correctionQuote())
              != null) throw invalid("CORRECTION_UNVERIFIED");
    }
    // 날짜가 없거나 사건 식별 문구가 다른 자료는 임의로 통합하지 않는다.
    String identity =
        normalize(draft.subject())
            + "\n"
            + draft.kind()
            + "\n"
            + draft.occurredOn()
            + "\n"
            + normalize(draft.identityQuote());
    if (draft.occurredOn() == null) identity += "\n" + source.key();
    return new PortfolioNewsEvent(
        hash(identity),
        draft.subject().strip(),
        draft.kind(),
        draft.occurredOn(),
        draft.identityQuote(),
        draft.factQuote(),
        draft.correctionQuote());
  }

  public Change change(String previousSourceKey, boolean alreadyObserved) {
    if (correctionQuote != null) return Change.CORRECTION;
    if (previousSourceKey != null) return Change.SOURCE_REVISION;
    return alreadyObserved ? Change.ADDITIONAL_SOURCE : Change.INITIAL;
  }

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException(reason);
  }

  public static boolean containsCompany(String fact, String name) {
    return Pattern.compile(
            "(?<![\\p{L}\\p{N}_])"
                + Pattern.quote(normalize(name))
                + "(?:(?:에게|에서|으로|과|와|은|는|이|가|을|를|의|에|도|만))?(?![\\p{L}\\p{N}_])")
        .matcher(normalize(fact))
        .find();
  }

  public static boolean validIdentity(String fact, String identity) {
    return identity != null
        && normalize(identity).length() >= 20
        && identity.length() <= 300
        && normalize(fact).contains(normalize(identity));
  }

  public static boolean compatibleQuotes(String first, String second) {
    return normalize(first).contains(normalize(second))
        || normalize(second).contains(normalize(first));
  }

  private static String normalize(String text) {
    return Normalizer.normalize(text, Normalizer.Form.NFC)
        .replaceAll("[\\p{Z}\\s]+", " ")
        .strip()
        .toLowerCase(Locale.ROOT);
  }

  private static String hash(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
