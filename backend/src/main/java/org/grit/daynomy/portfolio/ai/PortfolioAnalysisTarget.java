package org.grit.daynomy.portfolio.ai;

import org.grit.daynomy.portfolio.domain.PortfolioGroundedAnalysisInput;

public record PortfolioAnalysisTarget(String assetName, PortfolioGroundedAnalysisInput context) {
  public PortfolioAnalysisTarget(String assetName) {
    this(assetName, null);
  }
}
