package org.grit.daynomy.portfolio.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import org.grit.daynomy.portfolio.service.PortfolioAssetIdentityService;
import org.grit.daynomy.portfolio.service.PortfolioNewsCollectionScheduler;
import org.grit.daynomy.portfolio.service.PortfolioNewsCollectionService;
import org.grit.daynomy.portfolio.service.PortfolioNewsEventService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PortfolioNewsCollectionSettingsTest {
  private final ApplicationContextRunner context =
      new ApplicationContextRunner()
          .withInitializer(
              context ->
                  context
                      .getBeanFactory()
                      .setConversionService(ApplicationConversionService.getSharedInstance()))
          .withUserConfiguration(
              PortfolioNewsCollectionSettings.class, PortfolioNewsCollectionScheduler.class)
          .withBean(
              PortfolioNewsCollectionService.class,
              () -> mock(PortfolioNewsCollectionService.class))
          .withBean(PortfolioNewsEventService.class, () -> mock(PortfolioNewsEventService.class))
          .withBean(
              PortfolioAssetIdentityService.class, () -> mock(PortfolioAssetIdentityService.class));

  @Test
  void collectionIsDisabledByDefaultAndExplicitlyEnabled() {
    context.run(
        ctx -> {
          assertThat(ctx).doesNotHaveBean(PortfolioNewsCollectionScheduler.class);
          assertThat(ctx.getBean(PortfolioNewsCollectionSettings.class).maxTargets()).isEqualTo(6);
        });
    context
        .withPropertyValues("portfolio.analysis.collection.enabled=true")
        .run(ctx -> assertThat(ctx).hasSingleBean(PortfolioNewsCollectionScheduler.class));
  }

  @Test
  void enablingScheduledCollectionAlsoEnablesEventProcessingUnlessExplicitlyDisabled() {
    var repository = mock(org.grit.daynomy.portfolio.repository.PortfolioNewsEventRepository.class);
    var extractor = mock(org.grit.daynomy.portfolio.ai.PortfolioNewsEventExtractor.class);
    when(extractor.version()).thenReturn("v4");
    var eventContext =
        new ApplicationContextRunner()
            .withInitializer(
                c ->
                    c.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(
                PortfolioNewsCollectionSettings.class, PortfolioNewsEventService.class)
            .withBean(
                org.grit.daynomy.portfolio.repository.PortfolioNewsEventRepository.class,
                () -> repository)
            .withBean(
                org.grit.daynomy.portfolio.ai.PortfolioNewsEventExtractor.class, () -> extractor)
            .withPropertyValues("portfolio.analysis.collection.enabled=true");
    eventContext.run(c -> c.getBean(PortfolioNewsEventService.class).processPending());
    verify(repository).pending(eq("v4"), any(), eq(18));
    clearInvocations(repository, extractor);
    eventContext
        .withPropertyValues("portfolio.analysis.events.enabled=false")
        .run(c -> c.getBean(PortfolioNewsEventService.class).processPending());
    verifyNoInteractions(repository, extractor);
  }

  @Test
  void invalidBudgetIsRejected() {
    assertThatThrownBy(
            () ->
                new PortfolioNewsCollectionSettings(
                    0, 18, Duration.ofMinutes(2), Duration.ofDays(7)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new PortfolioNewsCollectionSettings(
                    6, 101, Duration.ofMinutes(2), Duration.ofDays(7)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new PortfolioNewsCollectionSettings(
                    6, 18, Duration.ofMinutes(10), Duration.ofDays(7)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
