package org.grit.daynomy.portfolio.repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class PortfolioNewsEventRepository {
  private final JdbcClient jdbc;

  @Transactional
  public void maintain(Instant now, Instant cutoff) {
    expire(now);
    // 계속 수집되는 동일 스냅샷의 완료 이력은 유지해 재분석을 방지한다.
    jdbc.sql(
            """
        DELETE FROM portfolio_news_event_extractions r WHERE completed_at < :cutoff
          AND NOT EXISTS (SELECT 1 FROM portfolio_news_sources s WHERE s.source_key=r.source_key)
        """)
        .param("cutoff", Timestamp.from(cutoff))
        .update();
    jdbc.sql(
            "DELETE FROM portfolio_news_events e WHERE NOT EXISTS (SELECT 1 FROM portfolio_news_event_evidence v WHERE v.event_key=e.event_key)")
        .update();
  }

  public List<PortfolioNewsCollection.Source> pending(String version, Instant now, int limit) {
    return jdbc.sql(
            """
        SELECT s.* FROM portfolio_news_sources s
        WHERE s.eligible_for_events=true AND NOT EXISTS (SELECT 1 FROM portfolio_news_event_extractions r WHERE r.source_key=s.source_key AND r.extraction_version=:version
          AND (r.status IN ('RUNNING','SUCCESS','EMPTY') OR r.started_at > :recent))
          AND (SELECT count(*) FROM portfolio_news_event_extractions r WHERE r.source_key=s.source_key AND r.extraction_version=:version) < 2
        ORDER BY s.first_collected_at,s.source_key LIMIT :limit
        """)
        .param("version", version)
        .param("recent", Timestamp.from(now.minus(Duration.ofHours(1))))
        .param("limit", limit)
        .query(
            (rs, row) ->
                new PortfolioNewsCollection.Source(
                    rs.getString("source_key"),
                    rs.getString("url"),
                    rs.getString("title"),
                    rs.getString("body"),
                    rs.getBoolean("body_truncated"),
                    rs.getObject("published_on", LocalDate.class)))
        .list();
  }

  @Transactional
  public Optional<UUID> claim(String sourceKey, String version, Instant now, int dailyLimit) {
    if (!jdbc.sql("SELECT pg_try_advisory_xact_lock(940101)").query(Boolean.class).single())
      return Optional.empty();
    expire(now);
    Instant dayStart =
        now.atZone(ZoneId.of("Asia/Seoul"))
            .toLocalDate()
            .atStartOfDay(ZoneId.of("Asia/Seoul"))
            .toInstant();
    boolean unavailable =
        jdbc.sql(
                """
        SELECT NOT EXISTS (SELECT 1 FROM portfolio_news_sources WHERE source_key=:key AND eligible_for_events=true)
          OR EXISTS (SELECT 1 FROM portfolio_news_event_extractions WHERE status='RUNNING')
          OR (SELECT count(*) FROM portfolio_news_event_extractions WHERE started_at >= :dayStart) >= :dailyLimit
          OR (SELECT count(*) FROM portfolio_news_event_extractions WHERE source_key=:key AND extraction_version=:version) >= 2
          OR EXISTS (SELECT 1 FROM portfolio_news_event_extractions WHERE source_key=:key AND extraction_version=:version
            AND (status IN ('SUCCESS','EMPTY') OR started_at > :recent))
        """)
            .param("key", sourceKey)
            .param("version", version)
            .param("dayStart", Timestamp.from(dayStart))
            .param("dailyLimit", dailyLimit)
            .param("recent", Timestamp.from(now.minus(Duration.ofHours(1))))
            .query(Boolean.class)
            .single();
    if (unavailable) return Optional.empty();
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO portfolio_news_event_extractions(id,source_key,extraction_version,started_at,status) VALUES (:id,:key,:version,:now,'RUNNING')")
        .param("id", id)
        .param("key", sourceKey)
        .param("version", version)
        .param("now", Timestamp.from(now))
        .update();
    return Optional.of(id);
  }

  @Transactional
  public boolean complete(
      UUID id,
      PortfolioNewsCollection.Source source,
      String version,
      List<PortfolioNewsEvent> events,
      Instant now) {
    // 원문 보관 기간 만료와 경합하면 원문 없는 근거를 만들지 않는다.
    var collectedAt =
        jdbc.sql(
                "SELECT first_collected_at FROM portfolio_news_sources WHERE source_key=:key FOR SHARE")
            .param("key", source.key())
            .query((rs, row) -> rs.getTimestamp(1).toInstant())
            .optional();
    if (collectedAt.isEmpty()) {
      fail(id, "SOURCE_EXPIRED", now);
      return false;
    }
    int changed =
        jdbc.sql(
                """
        UPDATE portfolio_news_event_extractions SET status=:status,completed_at=:now
        WHERE id=:id AND source_key=:key AND extraction_version=:version AND status='RUNNING'
        """)
            .param("status", events.isEmpty() ? "EMPTY" : "SUCCESS")
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("key", source.key())
            .param("version", version)
            .update();
    if (changed == 0) return false;
    String previous =
        jdbc.sql(
                """
        SELECT source_key FROM portfolio_news_sources WHERE url=:url AND first_collected_at < :collected
        ORDER BY first_collected_at DESC,source_key LIMIT 1
        """)
            .param("url", source.url())
            .param("collected", Timestamp.from(collectedAt.get()))
            .query(String.class)
            .optional()
            .orElse(null);
    for (var event : events) {
      boolean observed =
          jdbc.sql(
                  "SELECT EXISTS (SELECT 1 FROM portfolio_news_event_evidence WHERE event_key=:key AND source_key<>:source)")
              .param("key", event.key())
              .param("source", source.key())
              .query(Boolean.class)
              .single();
      jdbc.sql(
              """
          INSERT INTO portfolio_news_events(event_key,subject,event_type,occurred_on,identity_quote,created_at)
          VALUES (:key,:subject,:type,:date,:identity,:now) ON CONFLICT (event_key) DO NOTHING
          """)
          .param("key", event.key())
          .param("subject", event.subject())
          .param("type", event.kind().name())
          .param("date", event.occurredOn())
          .param("identity", event.identityQuote())
          .param("now", Timestamp.from(now))
          .update();
      jdbc.sql(
              """
          INSERT INTO portfolio_news_event_evidence(event_key,source_key,extraction_version,fact_quote,correction_quote,change_kind,previous_source_key,observed_at)
          VALUES (:event,:source,:version,:fact,:correction,:change,:previous,:observed)
          ON CONFLICT (event_key,source_key,extraction_version) DO NOTHING
          """)
          .param("event", event.key())
          .param("source", source.key())
          .param("version", version)
          .param("fact", event.factQuote())
          .param("correction", event.correctionQuote())
          .param("change", event.change(previous, observed).name())
          .param("previous", previous)
          .param("observed", Timestamp.from(collectedAt.get()))
          .update();
    }
    return true;
  }

  @Transactional
  public void fail(UUID id, String reason, Instant now) {
    jdbc.sql(
            "UPDATE portfolio_news_event_extractions SET status='FAILED',failure_reason=:reason,completed_at=:now WHERE id=:id AND status='RUNNING'")
        .param("reason", reason)
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  private void expire(Instant now) {
    jdbc.sql(
            """
        UPDATE portfolio_news_event_extractions SET status='FAILED',failure_reason='INTERRUPTED',completed_at=:now
        WHERE status='RUNNING' AND started_at < :expired
        """)
        .param("now", Timestamp.from(now))
        .param("expired", Timestamp.from(now.minus(Duration.ofMinutes(5))))
        .update();
  }
}
