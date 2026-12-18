package org.grit.daynomy.portfolio.domain;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** 이름은 후보 검색에만 사용하고, 연결 결과는 자산 ID로 표현한다. */
public record PortfolioAssetIdentity(
    long id, String name, String nameKo, String code, String market, List<String> aliases) {
  public PortfolioAssetIdentity {
    aliases = List.copyOf(aliases);
  }

  public record Match(Long assetId, String kind) {}

  public static String normalize(String value) {
    return value == null
        ? ""
        : Normalizer.normalize(value, Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replaceAll("[\\p{Z}\\s]+", " ")
            .strip();
  }

  private static String compact(String value) {
    return normalize(value).replace(" ", "");
  }

  public static Match match(String subject, List<PortfolioAssetIdentity> assets) {
    String key = compact(subject);
    if (key.length() < 2) return new Match(null, "UNMATCHED");
    var candidates = new LinkedHashMap<Long, String>();
    for (var asset : assets) {
      boolean name = key.equals(compact(asset.name)) || key.equals(compact(asset.nameKo));
      boolean alias = asset.aliases.stream().anyMatch(value -> key.equals(compact(value)));
      if (name || alias) candidates.put(asset.id, name ? "NAME" : "ALIAS");
    }
    if (candidates.size() > 1) return new Match(null, "AMBIGUOUS");
    if (candidates.isEmpty()) return new Match(null, "UNMATCHED");
    var result = candidates.entrySet().iterator().next();
    return new Match(result.getKey(), result.getValue());
  }

  /** 단순 동시 등장이나 검색 요약이 아니라, 원문의 명시적인 이름(거래소:코드) 표기만 수용한다. */
  public Optional<String> evidence(String alias, PortfolioAnalysisSourceDocument document) {
    String value = normalize(alias);
    if (value.length() < 2
        || value.length() > 200
        || market == null
        || market.isBlank()
        || code == null
        || code.isBlank()
        || value.equals(normalize(code))
        || document == null
        || document.body() == null) return Optional.empty();
    String qualified =
        Pattern.quote(normalize(market).replace('_', ' '))
            + "\\s*[:：]\\s*"
            + Pattern.quote(normalize(code));
    String expression =
        "(?<![\\p{L}\\p{N}_])" + Pattern.quote(value) + "\\s*\\(\\s*" + qualified + "\\s*\\)";
    var matcher = Pattern.compile(expression).matcher(normalize(document.body()));
    if (!matcher.find()) return Optional.empty();
    // 정규화된 인용문을 저장하며 원문 전체가 아닌 명시적 대응 구절만 보관한다.
    return Optional.of(matcher.group());
  }
}
