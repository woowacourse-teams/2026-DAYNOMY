package org.grit.daynomy.portfolio.ai;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 생성된 설명만 검사한다. 종목명, 출처 제목, URL에는 적용하지 않는다. */
public final class PortfolioAnalysisProse {
  private PortfolioAnalysisProse() {}

  public static void requireSupportedDates(String text, String evidence) {
    var dates = java.util.regex.Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}").matcher(text);
    while (dates.find()) {
      if (!evidence.contains(dates.group())) {
        throw new IllegalArgumentException("사건 날짜를 연결된 근거에서 확인할 수 없습니다.");
      }
    }
  }

  public static String normalize(String text) {
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException("분석 설명이 비어 있습니다.");
    }
    List<String> paragraphs = new ArrayList<>();
    for (String paragraph : text.strip().split("\\R\\s*\\R")) {
      String value =
          paragraph
              .strip()
              .replaceAll("유리한\\s*점\\s*[:：]\\s*", "유리한 점은 ")
              .replaceAll("불리한\\s*점\\s*[·/및과]*\\s*불확실성\\s*[:：]\\s*", "불리한 점과 불확실성은 ")
              .replaceAll("불리한\\s*점\\s*[:：]\\s*", "불리한 점은 ")
              .replaceAll("불확실성\\s*[:：]\\s*", "불확실성은 ")
              .replaceAll("\\s*;\\s*", ". ")
              .replace("밝혔습니다.", "밝혔어요.")
              .replaceAll("([았었였했됐졌])습니다\\.", "$1어요.")
              .replace("어렵습니다.", "어려워요.")
              .replace("않습니다.", "않아요.")
              .replace("아닙니다.", "아니에요.")
              .replace("보입니다.", "보여요.")
              .replace("되었습니다.", "됐어요.")
              .replace("했습니다.", "했어요.")
              .replace("됩니다.", "돼요.")
              .replace("있습니다.", "있어요.")
              .replace("없습니다.", "없어요.")
              .replace("입니다.", "이에요.")
              .replace("합니다.", "해요.")
              .replace("했다.", "했어요.")
              .replace("되었다.", "됐어요.")
              .replace("졌다.", "졌어요.")
              .replace("됐다.", "됐어요.")
              .replace("된다.", "돼요.")
              .replace("밝혔다.", "밝혔어요.")
              .replace("있었다.", "있었어요.")
              .replace("없었다.", "없었어요.")
              .replace("있다.", "있어요.")
              .replace("없다.", "없어요.")
              .replace("한다.", "해요.")
              .replace("이다.", "이에요.")
              .replace("냈다.", "냈어요.");
      if (value.endsWith("요")) {
        value += ".";
      }
      if (value.contains("\"\"\"")
          || value.contains("**")
          || value.contains("…")
          || value.contains("..")
          || value.contains("http://")
          || value.contains("https://")) {
        throw new IllegalArgumentException("분석 설명에는 말줄임표·세미콜론·URL을 사용할 수 없습니다.");
      }
      BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.KOREAN);
      sentences.setText(value);
      int start = sentences.first();
      for (int end = sentences.next();
          end != BreakIterator.DONE;
          start = end, end = sentences.next()) {
        String sentence = value.substring(start, end).strip();
        if (!(sentence.endsWith("요.") || sentence.endsWith("니다."))
            || !sentence.matches("(?s).*[가-힣]{2,}.*")
            || containsEnglishProse(sentence)) {
          throw new IllegalArgumentException("분석 설명은 한국어 존댓말과 온점으로 끝나야 합니다.");
        }
      }
      paragraphs.add(value);
    }
    return String.join("\n\n", paragraphs);
  }

  /** 원문 검증이 끝난 분석에만 사용한다. 원문 인용과 판단은 바꾸지 않고 표시 문장만 정리한다. */
  static PortfolioAnalysisResult.AssetImpactResult formatVerified(
      PortfolioAnalysisResult.AssetImpactResult verified) {
    if (verified.direction() == null
        || verified.impactLevel() == null
        || verified.sources().isEmpty()) {
      throw new IllegalArgumentException("근거가 확인된 분석만 문체를 보완할 수 있습니다.");
    }
    String judgment =
        switch (verified.direction()) {
          case POSITIVE -> "확인된 사건은 이 종목의 사업에 긍정적인 영향을 줄 수 있어요.";
          case NEGATIVE -> "확인된 사건은 이 종목의 사업에 부정적인 영향을 줄 수 있어요.";
          case NEUTRAL -> "확인된 사건이 이 종목의 사업에 미치는 영향은 어느 한쪽으로 뚜렷하지 않아요.";
        };
    String reason = normalizeOr(verified.reason(), judgment);
    return new PortfolioAnalysisResult.AssetImpactResult(
        verified.assetName(),
        verified.direction(),
        verified.impactLevel(),
        normalizeOr(verified.issueSummary(), reason),
        normalizeOr(verified.expectedReaction(), "뉴스의 사업 영향과 실제 주가 움직임은 구분해서 봐야 해요."),
        normalizeOr(verified.outlook(), "관련 사건의 후속 발표와 실제 사업 영향을 확인해 주세요."),
        reason,
        verified.evidenceSentence(),
        verified.sources(),
        verified.sortOrder(),
        verified.riskSearchStatus(),
        verified.noNewNews());
  }

  private static String normalizeOr(String text, String fallback) {
    try {
      return normalize(text);
    } catch (IllegalArgumentException invalidStyle) {
      return fallback;
    }
  }

  private static boolean containsEnglishProse(String sentence) {
    var phrases =
        java.util.regex.Pattern.compile("[A-Za-z]+(?:[ \t]+[A-Za-z]+){4,}").matcher(sentence);
    while (phrases.find()) {
      // 영문 고유명사 뒤에 한국어 조사가 이어지는 경우는 한국어 설명의 일부다.
      boolean properName =
          Arrays.stream(phrases.group().split("[ \t]+"))
              .allMatch(
                  word ->
                      Character.isUpperCase(word.charAt(0))
                          || Set.of("of", "the", "and", "for", "in", "on", "to").contains(word));
      boolean followedByParticle =
          sentence.substring(phrases.end()).matches("(?s)^(은|는|이|가|을|를|의|와|과|에|로|으로).*");
      if (!properName || !followedByParticle) return true;
    }
    return false;
  }
}
