package org.grit.daynomy.portfolio.domain;

import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 검증된 근거의 입력 묶음. 근거가 비었다는 사실은 뉴스 없음이나 중립을 뜻하지 않는다. */
public record PortfolioNewsEvidence(Map<Long, Group> assets, Group macro) {
  public PortfolioNewsEvidence {
    assets = Collections.unmodifiableMap(new LinkedHashMap<>(assets));
  }

  public record Group(List<Event> events, boolean pendingSourceUpdates, boolean undatedSources) {
    public Group {
      events = List.copyOf(events);
    }
  }

  public record Event(
      String key,
      String subject,
      PortfolioNewsEvent.Kind kind,
      LocalDate occurredOn,
      LocalDate relevantOn,
      List<Source> sources) {
    public Event {
      sources = List.copyOf(sources);
    }
  }

  public enum DateBasis {
    OCCURRENCE,
    PUBLICATION,
    CORRECTION_PUBLICATION
  }

  public record Source(
      String sourceKey,
      String url,
      String title,
      LocalDate publishedOn,
      String factQuote,
      String correctionQuote,
      PortfolioNewsEvent.Change change,
      String previousSourceKey,
      Instant observedAt,
      boolean bodyTruncated,
      DateBasis dateBasis) {}

  public record Candidate(
      Long assetId,
      String eventKey,
      String subject,
      PortfolioNewsEvent.Kind kind,
      LocalDate occurredOn,
      Source source,
      boolean superseded,
      boolean pendingSourceUpdate) {
    private boolean correction() {
      return source.change() == PortfolioNewsEvent.Change.CORRECTION
          && source.correctionQuote() != null;
    }

    private DateBasis basis() {
      if (correction() && source.publishedOn() != null) return DateBasis.CORRECTION_PUBLICATION;
      return occurredOn != null ? DateBasis.OCCURRENCE : DateBasis.PUBLICATION;
    }

    private LocalDate date() {
      return basis() == DateBasis.OCCURRENCE ? occurredOn : source.publishedOn();
    }

    private Source selectedSource() {
      return new Source(
          source.sourceKey(),
          source.url(),
          source.title(),
          source.publishedOn(),
          source.factQuote(),
          source.correctionQuote(),
          source.change(),
          source.previousSourceKey(),
          source.observedAt(),
          source.bodyTruncated(),
          basis());
    }
  }

  public static PortfolioNewsEvidence select(
      List<Long> assetIds, List<Candidate> candidates, LocalDate today) {
    var byAsset = new LinkedHashMap<Long, Group>();
    for (var id : new LinkedHashSet<>(assetIds)) {
      var rows = candidates.stream().filter(c -> id.equals(c.assetId())).toList();
      byAsset.put(id, group(rows, today, 5));
    }
    // 공통 경제 사건은 자산별 직접 영향으로 복제하지 않는다.
    var macro =
        candidates.stream()
            .filter(c -> c.assetId() == null && c.kind() == PortfolioNewsEvent.Kind.MACRO)
            .toList();
    return new PortfolioNewsEvidence(byAsset, group(macro, today, 3));
  }

  private static Group group(List<Candidate> rows, LocalDate today, int eventLimit) {
    boolean pending = rows.stream().anyMatch(Candidate::pendingSourceUpdate);
    boolean undated = rows.stream().anyMatch(c -> !c.superseded() && c.date() == null);
    var eligible =
        rows.stream()
            .filter(c -> !c.superseded() && c.date() != null)
            .filter(c -> !c.date().isBefore(today.minusDays(6)) && !c.date().isAfter(today))
            .filter(c -> c.occurredOn() == null || !c.occurredOn().isAfter(today))
            .filter(
                c -> c.source().publishedOn() == null || !c.source().publishedOn().isAfter(today))
            .sorted(
                Comparator.comparing(Candidate::correction)
                    .reversed()
                    .thenComparing(Candidate::date, Comparator.reverseOrder())
                    .thenComparing(c -> c.source().observedAt(), Comparator.reverseOrder())
                    .thenComparing(c -> c.source().sourceKey()))
            .toList();
    var grouped = new LinkedHashMap<String, List<Candidate>>();
    for (var row : eligible)
      grouped.computeIfAbsent(row.eventKey(), key -> new ArrayList<>()).add(row);
    var events = new ArrayList<Event>();
    for (var entry : grouped.entrySet()) {
      var distinct = new LinkedHashMap<String, Candidate>();
      for (var row : entry.getValue()) {
        // 같은 인용문 전재를 독립적인 추가 근거로 세지 않는다. 서로 다른 주장은 그대로 보존한다.
        String quote =
            normalize(row.source().factQuote()) + "\n" + normalize(row.source().correctionQuote());
        distinct.putIfAbsent(quote, row);
      }
      var selected = distinct.values().stream().limit(2).toList();
      var first = selected.getFirst();
      LocalDate relevant =
          selected.stream().map(Candidate::date).max(Comparator.naturalOrder()).orElseThrow();
      events.add(
          new Event(
              entry.getKey(),
              first.subject(),
              first.kind(),
              first.occurredOn(),
              relevant,
              selected.stream().map(Candidate::selectedSource).toList()));
    }
    var selectedEvents =
        events.stream()
            .sorted(Comparator.comparing(Event::relevantOn).reversed().thenComparing(Event::key))
            .limit(eventLimit)
            .toList();
    return new Group(selectedEvents, pending, undated);
  }

  private static String normalize(String value) {
    return value == null
        ? ""
        : Normalizer.normalize(value, Normalizer.Form.NFC).replaceAll("[\\p{Z}\\s]+", " ").strip();
  }
}
