package org.grit.daynomy.portfolio.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.TreeMap;

/** 개인 매수가·수익률과 독립적인 종목 통화 기준 가격 관측값. */
public record PortfolioAnalysisPriceContext(
    Status status,
    String currency,
    String priceType,
    LocalDate baseDate,
    Instant asOf,
    BigDecimal price,
    LocalDate comparisonDate,
    BigDecimal comparisonPrice,
    BigDecimal changeRate,
    int observationCount) {
  public enum Status {
    AVAILABLE,
    INSUFFICIENT_HISTORY,
    STALE_PRICE,
    UNAVAILABLE,
    AMBIGUOUS_ASSET,
    LOOKUP_FAILED
  }

  public record Observation(LocalDate date, Instant asOf, BigDecimal price, String type) {}

  public static PortfolioAnalysisPriceContext unavailable(Status status) {
    return new PortfolioAnalysisPriceContext(
        status, null, null, null, null, null, null, null, null, 0);
  }

  /** AI가 생략하거나 반대로 설명할 수 없는 서버 관측값. 사업 영향 판단과 분리한다. */
  public String explanation() {
    if (status == Status.STALE_PRICE) {
      return (baseDate == null ? "" : "마지막 가격 기준일은 " + baseDate + "이에요. ")
          + "가격 자료가 오래되어 현재 가격 흐름을 판단할 수 없어요.";
    }
    if (status == Status.INSUFFICIENT_HISTORY) return "비교할 가격 이력이 부족해 기간별 등락을 판단할 수 없어요.";
    if (status != Status.AVAILABLE
        || comparisonDate == null
        || baseDate == null
        || !comparisonDate.isBefore(baseDate)
        || changeRate == null
        || currency == null
        || currency.isBlank()
        || !("CLOSE".equals(priceType) || "DELAYED".equals(priceType)))
      return "확인된 가격 자료가 없어 현재 가격 흐름을 판단할 수 없어요.";
    String movement =
        changeRate.signum() == 0
            ? "변동이 없었어요."
            : changeRate.abs().stripTrailingZeros().toPlainString()
                + "% "
                + (changeRate.signum() > 0 ? "상승했어요." : "하락했어요.");
    String kind = "CLOSE".equals(priceType) ? "종가" : "지연 시세";
    String observation =
        "DELAYED".equals(priceType) && asOf != null
            ? " 관측 시각은 "
                + DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'KST'")
                    .withZone(ZoneId.of("Asia/Seoul"))
                    .format(asOf)
                + "예요."
            : "";
    return comparisonDate
        + " 대비 "
        + baseDate
        + "의 "
        + currency
        + " 기준 "
        + kind
        + "는 "
        + movement
        + observation
        + " 이는 두 날짜 사이의 관측 결과이며 실시간 가격이 아니에요. 뉴스의 사업 영향 판단과는 구분해서 봐야 해요.";
  }

  public static PortfolioAnalysisPriceContext calculate(
      String currency, List<Observation> observations, LocalDate from, LocalDate to, Instant now) {
    var daily = new TreeMap<LocalDate, Observation>();
    observations.stream()
        .filter(
            point ->
                point.date() != null
                    && !point.date().isAfter(to)
                    && point.price() != null
                    && point.price().signum() > 0
                    && (point.asOf() == null || !point.asOf().isAfter(now)))
        .forEach(point -> daily.put(point.date(), point));
    if (daily.isEmpty()) return unavailable(Status.UNAVAILABLE);
    var latest = daily.lastEntry().getValue();
    var period = daily.tailMap(from, true);
    int count = period.size();
    var first = period.isEmpty() ? null : period.firstEntry().getValue();
    boolean comparable = first != null && first.date().isBefore(latest.date());
    BigDecimal rate =
        comparable
            ? latest
                .price()
                .subtract(first.price())
                .multiply(BigDecimal.valueOf(100))
                .divide(first.price(), 2, RoundingMode.HALF_UP)
            : null;
    return new PortfolioAnalysisPriceContext(
        latest.date().isBefore(to.minusDays(7))
            ? Status.STALE_PRICE
            : comparable ? Status.AVAILABLE : Status.INSUFFICIENT_HISTORY,
        currency,
        latest.type(),
        latest.date(),
        latest.asOf(),
        latest.price(),
        comparable ? first.date() : null,
        comparable ? first.price() : null,
        rate,
        count);
  }
}
