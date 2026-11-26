package org.grit.daynomy.portfolio.service;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import org.grit.daynomy.portfolio.ai.PortfolioNewsEventExtractor;
import org.grit.daynomy.portfolio.domain.PortfolioNewsEvidence;
import org.grit.daynomy.portfolio.repository.PortfolioNewsEventRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 다음 분석 단계가 호출할 조회 진입점. 검색이나 AI 호출, API 응답 변경은 수행하지 않는다. */
@Service
public class PortfolioNewsEvidenceService {
  private final PortfolioNewsEventRepository repository;
  private final PortfolioNewsEventExtractor extractor;
  private final Clock clock;

  @Autowired
  public PortfolioNewsEvidenceService(
      PortfolioNewsEventRepository repository, PortfolioNewsEventExtractor extractor) {
    this(repository, extractor, Clock.systemUTC());
  }

  PortfolioNewsEvidenceService(
      PortfolioNewsEventRepository repository, PortfolioNewsEventExtractor extractor, Clock clock) {
    this.repository = repository;
    this.extractor = extractor;
    this.clock = clock;
  }

  public PortfolioNewsEvidence select(List<Long> assetIds) {
    if (assetIds == null || assetIds.stream().anyMatch(id -> id == null || id <= 0))
      throw new IllegalArgumentException("분석할 자산 ID를 확인하세요.");
    var ids = assetIds.stream().distinct().toList();
    var now = clock.instant();
    var candidates =
        ids.isEmpty()
            ? List.<PortfolioNewsEvidence.Candidate>of()
            : repository.evidenceForAssets(ids, extractor.version(), now);
    return PortfolioNewsEvidence.select(
        ids, candidates, now.atZone(ZoneId.of("Asia/Seoul")).toLocalDate());
  }
}
