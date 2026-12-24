package org.grit.daynomy.portfolio.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 원문 확보 상태만 표현한다. 사실 검증이나 투자 영향 판단 결과가 아니다. */
public record PortfolioNewsCollection(
    Status status, int candidateCount, List<Source> sources, String failureReason) {
  public enum Status {
    SUCCESS,
    EMPTY,
    PARTIAL,
    FAILED
  }

  public PortfolioNewsCollection {
    sources = List.copyOf(sources);
  }

  public static PortfolioNewsCollection collected(
      List<String> urls, Map<String, Optional<PortfolioAnalysisSourceDocument>> fetched) {
    var sources =
        urls.stream()
            .distinct()
            .flatMap(
                url ->
                    fetched
                        .getOrDefault(url, Optional.empty())
                        .filter(document -> document.body() != null && !document.body().isBlank())
                        .map(document -> Source.from(url, document))
                        .stream())
            .toList();
    int count = (int) urls.stream().distinct().count();
    Status status =
        count == 0
            ? Status.EMPTY
            : sources.isEmpty()
                ? Status.FAILED
                : sources.size() == count ? Status.SUCCESS : Status.PARTIAL;
    return new PortfolioNewsCollection(
        status, count, sources, sources.size() < count ? "SOURCE_UNAVAILABLE" : null);
  }

  public static PortfolioNewsCollection failed(String reason) {
    return new PortfolioNewsCollection(Status.FAILED, 0, List.of(), reason);
  }

  public record Source(
      String key,
      String url,
      String title,
      String body,
      boolean bodyTruncated,
      LocalDate publishedOn) {
    private static final int MAX_BODY_LENGTH = 20_000;

    public static Source from(String url, PortfolioAnalysisSourceDocument document) {
      String normalizedUrl = PortfolioAnalysisSourcePolicy.normalize(url);
      String title = document.title() == null ? "" : document.title();
      // 같은 URL의 본문·제목·발표일 변경도 별도 스냅샷으로 보관한다.
      String content =
          normalizedUrl + "\n" + title + "\n" + document.publishedOn() + "\n" + document.body();
      String key;
      try {
        key =
            HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(content.getBytes(StandardCharsets.UTF_8)));
      } catch (NoSuchAlgorithmException impossible) {
        throw new IllegalStateException(impossible);
      }
      String body = document.body();
      int end = Math.min(body.length(), MAX_BODY_LENGTH);
      if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
      return new Source(
          key,
          normalizedUrl,
          title,
          body.substring(0, end),
          end < body.length(),
          document.publishedOn());
    }
  }
}
