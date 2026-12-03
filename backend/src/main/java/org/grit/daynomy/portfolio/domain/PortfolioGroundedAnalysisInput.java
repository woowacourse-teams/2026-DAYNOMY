package org.grit.daynomy.portfolio.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;

/** 개인 보유 비중·매수가를 포함하지 않는 종목 공통 분석 입력. */
public record PortfolioGroundedAnalysisInput(
    Long assetId,
    String identityStatus,
    LocalDate asOfDate,
    PortfolioNewsEvidence.Group direct,
    PortfolioNewsEvidence.Group macro,
    PortfolioAnalysisPriceContext price) {
  private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

  public String cacheVersion() {
    try {
      return "grounded-v2-"
          + HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(MAPPER.writeValueAsString(this).getBytes(StandardCharsets.UTF_8)));
    } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
      throw new IllegalStateException("분석 입력 버전을 계산하지 못했습니다.", failure);
    }
  }
}
