package org.grit.daynomy.portfolio.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record PortfolioNewsCollectionSettings(
    @Value("${portfolio.analysis.collection.max-targets:6}") int maxTargets,
    @Value("${portfolio.analysis.collection.daily-limit:36}") int dailyLimit,
    @Value("${portfolio.analysis.collection.max-duration:3m}") Duration maxDuration,
    @Value("${portfolio.analysis.collection.retention:7d}") Duration retention) {
  public PortfolioNewsCollectionSettings {
    if (maxTargets < 3
        || maxTargets > 20
        || dailyLimit < 1
        || dailyLimit > 100
        || maxDuration.compareTo(Duration.ofMinutes(1)) < 0
        || maxDuration.compareTo(Duration.ofMinutes(3)) > 0
        || retention.compareTo(Duration.ofDays(1)) < 0
        || retention.compareTo(Duration.ofDays(30)) > 0) {
      throw new IllegalArgumentException("포트폴리오 뉴스 수집 한도 설정을 확인하세요.");
    }
  }
}
