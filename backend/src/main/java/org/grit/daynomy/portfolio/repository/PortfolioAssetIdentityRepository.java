package org.grit.daynomy.portfolio.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.grit.daynomy.portfolio.domain.PortfolioAssetIdentity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class PortfolioAssetIdentityRepository {
  private final JdbcClient jdbc;

  public record Subject(
      String eventKey, String subject, String kind, String sourceKey, String version) {
    public Subject(String eventKey, String subject, String kind) {
      this(eventKey, subject, kind, null, null);
    }

    public boolean relatedCompany() {
      return sourceKey != null;
    }
  }

  public List<PortfolioAssetIdentity> assets() {
    return jdbc.sql(
            """
      SELECT a.id,a.name,a.name_ko,a.asset_code,a.market,
        ARRAY(SELECT x.alias FROM portfolio_asset_aliases x WHERE x.asset_id=a.id ORDER BY x.alias) AS aliases
      FROM assets a WHERE a.listed=true AND a.category IN ('STOCK','ETF') ORDER BY a.id
      """)
        .query(
            (rs, row) ->
                new PortfolioAssetIdentity(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("name_ko"),
                    rs.getString("asset_code"),
                    rs.getString("market"),
                    List.of((String[]) rs.getArray("aliases").getArray())))
        .list();
  }

  public List<Subject> pending() {
    return jdbc.sql(
            """
      SELECT event_key,subject,event_type,source_key,extraction_version FROM (
        SELECT e.event_key,e.subject,e.event_type,NULL::varchar AS source_key,
          NULL::varchar AS extraction_version,m.checked_at,e.created_at
        FROM portfolio_news_events e
        LEFT JOIN portfolio_event_asset_matches m ON m.event_key=e.event_key
        WHERE EXISTS (SELECT 1 FROM portfolio_news_event_evidence v WHERE v.event_key=e.event_key)
        UNION ALL
        SELECT e.event_key,c.company_name,e.event_type,c.source_key,c.extraction_version,c.checked_at,e.created_at
        FROM portfolio_news_event_companies c JOIN portfolio_news_events e ON e.event_key=c.event_key
      ) subjects
      ORDER BY checked_at NULLS FIRST,created_at DESC,event_key,source_key,subject LIMIT 200
      """)
        .query(
            (rs, row) ->
                new Subject(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5)))
        .list();
  }

  public List<Subject> relatedCompanies(String eventKey) {
    return jdbc.sql(
            """
        SELECT c.event_key,c.company_name,e.event_type,c.source_key,c.extraction_version
        FROM portfolio_news_event_companies c JOIN portfolio_news_events e ON e.event_key=c.event_key
        WHERE c.event_key=:key ORDER BY c.source_key,c.company_name
        """)
        .param("key", eventKey)
        .query(
            (rs, row) ->
                new Subject(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5)))
        .list();
  }

  // 검색의 출발점일 뿐 동일 기업이라는 증거로 사용하지 않는다.
  public List<Long> candidates(String eventKey) {
    return jdbc.sql(
            """
      SELECT DISTINCT a.id FROM portfolio_news_event_evidence v
      JOIN portfolio_news_collection_runs r ON jsonb_exists(r.source_keys,v.source_key)
      JOIN assets a ON r.target_key IN ('asset:' || a.id, 'recovery:asset:' || a.id,
        'evidence:asset:' || a.id, 'recovery:evidence:asset:' || a.id)
      WHERE v.event_key=:key AND a.listed=true AND a.category='STOCK'
        AND EXISTS (SELECT 1 FROM portfolio_holdings h WHERE h.asset_id=a.id AND h.quantity>0)
      ORDER BY a.id LIMIT 3
      """)
        .param("key", eventKey)
        .query(Long.class)
        .list();
  }

  public void record(Subject subject, PortfolioAssetIdentity.Match match, Instant now) {
    if (subject.relatedCompany()) {
      jdbc.sql(
              """
          UPDATE portfolio_news_event_companies SET asset_id=:asset,match_kind=:kind,checked_at=:now
          WHERE event_key=:key AND source_key=:source AND extraction_version=:version AND company_name=:name
            AND NOT (match_kind IN ('NAME','ALIAS') AND :kind='UNMATCHED')
          """)
          .param("asset", match.assetId())
          .param("kind", match.kind())
          .param("now", Timestamp.from(now))
          .param("key", subject.eventKey())
          .param("source", subject.sourceKey())
          .param("version", subject.version())
          .param("name", subject.subject())
          .update();
      return;
    }
    jdbc.sql(
            """
      INSERT INTO portfolio_event_asset_matches(event_key,asset_id,match_kind,checked_at)
      SELECT :key,:asset,:kind,:now WHERE EXISTS (SELECT 1 FROM portfolio_news_events WHERE event_key=:key)
      ON CONFLICT(event_key) DO UPDATE SET asset_id=EXCLUDED.asset_id,match_kind=EXCLUDED.match_kind,checked_at=EXCLUDED.checked_at
      WHERE NOT (portfolio_event_asset_matches.match_kind IN ('NAME','ALIAS') AND EXCLUDED.match_kind='UNMATCHED')
      """)
        .param("key", subject.eventKey())
        .param("asset", match.assetId())
        .param("kind", match.kind())
        .param("now", Timestamp.from(now))
        .update();
  }

  @Transactional
  public boolean saveAlias(
      UUID run, PortfolioAssetIdentity asset, String alias, String url, String quote, Instant now) {
    // 같은 이름을 동시에 다른 자산에 등록하는 경합을 직렬화한다.
    jdbc.sql("SELECT pg_advisory_xact_lock(940102)")
        .query(
            rs -> {
              rs.next();
              return true;
            });
    var match = PortfolioAssetIdentity.match(alias, assets());
    if (match.kind().equals("AMBIGUOUS")
        || (match.assetId() != null && match.assetId() != asset.id())) return false;
    return jdbc.sql(
                """
      INSERT INTO portfolio_asset_aliases(asset_id,alias,normalized_alias,source_url,evidence_quote,verified_at)
      SELECT :asset,:alias,:normalized,:url,:quote,:now
      WHERE EXISTS (SELECT 1 FROM portfolio_news_collection_runs r
        JOIN portfolio_news_sources s ON jsonb_exists(r.source_keys,s.source_key)
        WHERE r.id=:run AND r.status IN ('SUCCESS','PARTIAL') AND s.url=:url)
      ON CONFLICT(asset_id,normalized_alias) DO UPDATE SET source_url=EXCLUDED.source_url,
        evidence_quote=EXCLUDED.evidence_quote,verified_at=EXCLUDED.verified_at
      """)
            .param("asset", asset.id())
            .param("alias", alias)
            .param("normalized", PortfolioAssetIdentity.normalize(alias))
            .param("url", url)
            .param("quote", quote)
            .param("now", Timestamp.from(now))
            .param("run", run)
            .update()
        > 0;
  }
}
