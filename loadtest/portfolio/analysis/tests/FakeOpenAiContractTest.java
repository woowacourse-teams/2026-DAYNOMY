package org.grit.daynomy.portfolio.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.DnsResolver;
import org.grit.daynomy.market.domain.asset.ImpactDirection;
import org.grit.daynomy.portfolio.dto.PortfolioAnalysisResponse;
import org.grit.daynomy.portfolio.dto.PortfolioAnalysisSourceResponse;
import org.grit.daynomy.portfolio.dto.PortfolioAssetImpactResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

class FakeOpenAiContractTest {
  @TempDir Path temporary;

  @Test
  void realClientsSearchFetchVerifyAnalyzeRefreshAndSummarizeSyntheticData() throws Exception {
    int apiPort;
    int sourcePort;
    try (var api = new ServerSocket(0);
        var source = new ServerSocket(0)) {
      apiPort = api.getLocalPort();
      sourcePort = source.getLocalPort();
    }
    var log = temporary.resolve("fake.log");
    var builder =
        new ProcessBuilder(
            "python3",
            System.getProperty("fake.openai.script"),
            "--port",
            Integer.toString(apiPort),
            "--source-port",
            Integer.toString(sourcePort),
            "--source-base-url",
            "http://fixture.example:" + sourcePort,
            "--analysis-delay",
            "0",
            "--summary-delay",
            "0");
    builder.environment().clear();
    builder.environment().put("PATH", "/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin");
    builder.redirectErrorStream(true).redirectOutput(log.toFile());
    var process = builder.start();
    try {
      String base = "http://127.0.0.1:" + apiPort;
      awaitReady(base, process, log);
      // Test-only transport routing. Production public-address validation stays intact.
      var resolver =
          new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
              if (!host.equals("fixture.example"))
                throw new UnknownHostException("Unexpected fixture host");
              return new InetAddress[] {InetAddress.getLoopbackAddress()};
            }

            @Override
            public String resolveCanonicalHostname(String host) {
              return host;
            }
          };
      try (var documents =
          new PortfolioAnalysisDocumentClient(
              PortfolioAnalysisDocumentClient.createHttpClient(resolver))) {
        var client =
            new OpenAiPortfolioAnalysisClient(
                RestClient.builder(),
                base + "/v1",
                "synthetic-key",
                "test-model",
                "test-search",
                1,
                new PortfolioAnalysisEvidenceVerifier(documents));
        var targets =
            List.of(new PortfolioAnalysisTarget("가상종목가"), new PortfolioAnalysisTarget("가상종목나"));
        var result = client.analyze(targets);
        assertThat(result.impacts())
            .hasSize(2)
            .allSatisfy(
                impact -> {
                  assertThat(impact.direction()).isEqualTo(ImpactDirection.NEUTRAL);
                  assertThat(impact.sources()).hasSize(1);
                  assertThat(impact.sources().getFirst().factQuote()).contains(impact.assetName());
                  assertThat(impact.sources().getFirst().publishedOn()).isNotNull();
                  assertThat(impact.riskSearchStatus()).isEqualTo("NOT_FOUND");
                });
        var previous =
            new ObjectMapper().findAndRegisterModules().writeValueAsString(result.impacts());
        var refreshed = client.refresh(targets, previous);
        assertThat(refreshed.impacts())
            .hasSize(2)
            .allSatisfy(
                impact -> {
                  assertThat(impact.direction()).isEqualTo(ImpactDirection.NEUTRAL);
                  assertThat(impact.sources()).hasSize(1);
                });
        assertThat(refreshed.sources()).isEqualTo(result.sources());
        var response =
            new PortfolioAnalysisResponse(
                2,
                2,
                ImpactDirection.NEUTRAL,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                Instant.now(),
                "",
                result.impacts().stream()
                    .map(impact -> PortfolioAssetImpactResponse.of(impact, new BigDecimal("50")))
                    .toList(),
                result.sources().stream().map(PortfolioAnalysisSourceResponse::from).toList());
        var narrative =
            new PortfolioAnalysisNarrative(
                RestClient.builder(), base + "/v1", "synthetic-key", "test-model");
        assertThat(narrative.summarize(response)).contains("가상 분석", "실제 정보");
        assertThat(Files.readString(log))
            .contains(
                "\"operation\": \"source_search\"",
                "\"operation\": \"analysis\"",
                "\"operation\": \"summary\"")
            .doesNotContain("synthetic-key", "가상종목", "unsupported_portfolio_request");
      }
    } finally {
      process.destroy();
      if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
    }
  }

  private void awaitReady(String base, Process process, Path log) throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < deadline && process.isAlive()) {
        try {
          var response =
              http.send(
                  HttpRequest.newBuilder(URI.create(base + "/health"))
                      .timeout(Duration.ofSeconds(1))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
          if (response.statusCode() == 200) return;
        } catch (java.io.IOException starting) {
          /* Local listener is still starting. */
        }
        Thread.sleep(50);
      }
    }
    throw new AssertionError("Synthetic server did not start: " + Files.readString(log));
  }
}
