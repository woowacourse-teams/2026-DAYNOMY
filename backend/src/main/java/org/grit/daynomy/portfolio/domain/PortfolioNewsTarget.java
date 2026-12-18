package org.grit.daynomy.portfolio.domain;

/** 검색 대상이며, 검색된 사건의 영향 관계를 확정하는 값은 아니다. */
public record PortfolioNewsTarget(String key, String query) {}
