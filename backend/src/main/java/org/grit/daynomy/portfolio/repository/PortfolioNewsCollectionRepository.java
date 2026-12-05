package org.grit.daynomy.portfolio.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.grit.daynomy.portfolio.domain.PortfolioNewsCollection;
import org.grit.daynomy.portfolio.domain.PortfolioNewsTarget;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class PortfolioNewsCollectionRepository {
  private final JdbcClient jdbc;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  public List<PortfolioNewsTarget> targets(int limit) {
    return jdbc.sql(
            """
        WITH targets AS (
          SELECT 'macro:KR' AS key, '한국 경제 금리 환율 정책 규제 주요 경제지표' AS query
          UNION ALL SELECT 'macro:US', '미국 세계 경제 금리 무역 정책 규제 주요 경제지표'
          UNION ALL
          SELECT 'asset:' || a.id, concat_ws(' / ', a.name, nullif(a.name_ko, ''), (SELECT string_agg(x.alias, ' / ' ORDER BY x.alias) FROM portfolio_asset_aliases x WHERE x.asset_id=a.id)) || ' (' || a.asset_code || ', ' || coalesce(a.market, '') || ') 기업 주요 뉴스'
          FROM assets a WHERE a.listed = true AND a.category IN ('STOCK', 'ETF')
            AND EXISTS (SELECT 1 FROM portfolio_holdings h WHERE h.asset_id = a.id AND h.quantity > 0)
        )
        SELECT t.key, t.query FROM targets t
        LEFT JOIN portfolio_news_collection_runs r ON r.target_key = t.key
        GROUP BY t.key, t.query ORDER BY max(r.started_at) NULLS FIRST, CASE WHEN t.key LIKE 'macro:%' THEN 0 ELSE 1 END, t.key LIMIT :limit
        """)
        .param("limit", limit)
        .query((rs, row) -> new PortfolioNewsTarget(rs.getString("key"), rs.getString("query")))
        .list();
  }

  /** 근거 복구 시 최근에 이미 읽은 기사만 제외한다. 같은 언론사의 다른 기사는 허용한다. */
  public List<String> recentSourceUrls(String assetKey, Instant since) {
    return jdbc.sql(
            """
        SELECT DISTINCT s.url FROM portfolio_news_collection_runs r
        JOIN portfolio_news_sources s ON jsonb_exists(r.source_keys, s.source_key)
        WHERE r.target_key IN (:key, 'recovery:' || :key, 'evidence:' || :key,
          'recovery:evidence:' || :key) AND r.started_at >= :since
        ORDER BY s.url LIMIT 30
        """)
        .param("key", assetKey)
        .param("since", Timestamp.from(since))
        .query(String.class)
        .list();
  }

  /** 횟수 예약은 짧은 트랜잭션에서 수행하며 외부 호출 중 DB 잠금을 유지하지 않는다. */
  @Transactional
  public Optional<UUID> claim(String targetKey, Instant now, int dailyLimit) {
    boolean locked =
        jdbc.sql("SELECT pg_try_advisory_xact_lock(940100)").query(Boolean.class).single();
    if (!locked) return Optional.empty();
    jdbc.sql(
            """
        UPDATE portfolio_news_collection_runs SET status = 'FAILED', completed_at = :now,
          failure_reason = 'INTERRUPTED' WHERE status = 'RUNNING' AND started_at < :expired
        """)
        .param("now", Timestamp.from(now))
        .param("expired", Timestamp.from(now.minus(Duration.ofMinutes(5))))
        .update();
    Instant dayStart =
        now.atZone(ZoneId.of("Asia/Seoul"))
            .toLocalDate()
            .atStartOfDay(ZoneId.of("Asia/Seoul"))
            .toInstant();
    boolean unavailable =
        jdbc.sql(
                """
        SELECT EXISTS (SELECT 1 FROM portfolio_news_collection_runs WHERE status = 'RUNNING')
          OR (SELECT count(*) FROM portfolio_news_collection_runs WHERE started_at >= :dayStart) >= :dailyLimit
          OR (:alias AND (SELECT count(*) FROM portfolio_news_collection_runs WHERE target_key LIKE 'alias:%' AND started_at >= :dayStart) >= 6)
          OR EXISTS (SELECT 1 FROM portfolio_news_collection_runs WHERE target_key = :key AND started_at >= :recent)
        """)
            .param("dayStart", Timestamp.from(dayStart))
            .param("dailyLimit", dailyLimit)
            .param("key", targetKey)
            .param("alias", targetKey.startsWith("alias:"))
            .param(
                "recent",
                Timestamp.from(
                    now.minus(Duration.ofHours(targetKey.startsWith("alias:") ? 24 : 1))))
            .query(Boolean.class)
            .single();
    if (unavailable) return Optional.empty();
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO portfolio_news_collection_runs(id, target_key, started_at, status) VALUES (:id, :key, :now, 'RUNNING')")
        .param("id", id)
        .param("key", targetKey)
        .param("now", Timestamp.from(now))
        .update();
    return Optional.of(id);
  }

  @Transactional
  public boolean complete(UUID id, PortfolioNewsCollection result, Instant now) {
    String keys;
    try {
      keys =
          MAPPER.writeValueAsString(
              result.sources().stream().map(PortfolioNewsCollection.Source::key).toList());
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException(impossible);
    }
    int updated =
        jdbc.sql(
                """
        UPDATE portfolio_news_collection_runs SET status = :status, completed_at = :now,
          candidate_count = :count, source_keys = CAST(:keys AS jsonb), failure_reason = :reason
        WHERE id = :id AND status = 'RUNNING'
        """)
            .param("status", result.status().name())
            .param("now", Timestamp.from(now))
            .param("count", result.candidateCount())
            .param("keys", keys)
            .param("reason", result.failureReason())
            .param("id", id)
            .update();
    if (updated == 0) return false;
    for (var source : result.sources()) {
      jdbc.sql(
              """
          INSERT INTO portfolio_news_sources(source_key, url, title, body, body_truncated,
            published_on, first_collected_at, last_collected_at, eligible_for_events)
          VALUES (:key, :url, :title, :body, :truncated, :published, :now, :now,
            (SELECT target_key NOT LIKE 'alias:%' OR target_key LIKE 'alias:%:news' FROM portfolio_news_collection_runs WHERE id=:run))
          ON CONFLICT (source_key) DO UPDATE SET last_collected_at = greatest(portfolio_news_sources.last_collected_at, EXCLUDED.last_collected_at),
            eligible_for_events = portfolio_news_sources.eligible_for_events OR EXCLUDED.eligible_for_events
          """)
          .param("run", id)
          .param("key", source.key())
          .param("url", source.url())
          .param("title", source.title())
          .param("body", source.body())
          .param("truncated", source.bodyTruncated())
          .param("published", source.publishedOn())
          .param("now", Timestamp.from(now))
          .update();
    }
    return true;
  }

  @Transactional
  public void deleteExpired(Instant cutoff) {
    jdbc.sql(
            "DELETE FROM portfolio_news_collection_runs WHERE status <> 'RUNNING' AND completed_at < :cutoff")
        .param("cutoff", Timestamp.from(cutoff))
        .update();
    jdbc.sql("DELETE FROM portfolio_news_sources WHERE last_collected_at < :cutoff")
        .param("cutoff", Timestamp.from(cutoff))
        .update();
  }
}
