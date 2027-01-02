package org.grit.daynomy.news.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.grit.daynomy.common.exception.BusinessException;
import org.grit.daynomy.external.openai.OpenAiImageGenerator;
import org.grit.daynomy.external.s3.S3ImageStorage;
import org.grit.daynomy.market.domain.analysis.NewsMarketAnalysis;
import org.grit.daynomy.news.domain.Category;
import org.grit.daynomy.news.domain.News;
import org.grit.daynomy.news.domain.NewsStatus;
import org.grit.daynomy.news.dto.AdminNewsUpdateRequest;
import org.grit.daynomy.news.exception.NewsErrorCode;
import org.grit.daynomy.news.repository.NewsRepository;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@ActiveProfiles("test")
@SpringBootTest
class AdminNewsImageConcurrencyTest extends SharedDatabaseTest {
  private static final String OLD_IMAGE = "https://example.test/old.webp";
  private static final S3ImageStorage.StoredImage UPLOADED =
      new S3ImageStorage.StoredImage("new.webp", "https://example.test/new.webp");
  private static final byte[] WEBP = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};

  @Autowired AdminNewsService service;
  @Autowired NewsRepository news;
  @Autowired PlatformTransactionManager transactions;
  @MockitoBean S3ImageStorage storage;
  @MockitoBean OpenAiImageGenerator images;
  @MockitoBean NewsPublishAiService analysis;

  @ParameterizedTest
  @CsvSource({
    "true,UPDATE",
    "false,UPDATE",
    "true,DELETE",
    "false,DELETE",
    "true,REJECT",
    "false,REJECT",
    "true,PUBLISH",
    "false,PUBLISH"
  })
  void imageCompletionPreservesConcurrentChanges(boolean generate, String action) throws Exception {
    Long id = draft();
    var uploading = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var uploadInTransaction = new AtomicBoolean();
    when(storage.upload(any(), eq("webp"), eq("image/webp")))
        .thenAnswer(
            invocation -> {
              uploadInTransaction.set(
                  TransactionSynchronizationManager.isActualTransactionActive());
              uploading.countDown();
              assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
              return UPLOADED;
            });
    if (generate) when(images.generateEconomicNewsImage(any(), any(), any())).thenReturn(WEBP);
    if (action.equals("PUBLISH")) {
      when(analysis.analyze(any()))
          .thenReturn(
              new NewsPublishAiService.Analysis(List.of(), new NewsMarketAnalysis("위험", "지표")));
    }
    var executor = Executors.newSingleThreadExecutor();
    try {
      var result =
          executor.submit(
              () ->
                  generate
                      ? service.generateImage(id)
                      : service.selectImage(
                          id, new MockMultipartFile("image", "image.webp", "image/webp", WEBP)));
      assertThat(uploading.await(10, TimeUnit.SECONDS)).isTrue();
      switch (action) {
        case "UPDATE" ->
            service.update(
                id, new AdminNewsUpdateRequest("수정 제목", "수정 본문", List.of(), Category.ETF), null);
        case "DELETE" -> service.delete(id);
        case "REJECT" -> service.reject(id);
        case "PUBLISH" -> service.publish(id);
        default -> throw new IllegalArgumentException(action);
      }
      resume.countDown();
      Throwable failure = null;
      try {
        result.get(10, TimeUnit.SECONDS);
      } catch (ExecutionException exception) {
        failure = exception.getCause();
      }
      News saved = news.findById(id).orElseThrow();
      if (action.equals("UPDATE")) {
        assertThat(saved.getTitle()).isEqualTo("수정 제목");
        assertThat(saved.getContent()).isEqualTo("수정 본문");
        assertThat(saved.getCategory()).isEqualTo(Category.ETF);
      }
      if (action.equals("DELETE") || action.equals("REJECT")) {
        assertThat(saved.getStatus())
            .isEqualTo(action.equals("DELETE") ? NewsStatus.DELETED : NewsStatus.REJECTED);
        assertThat(failure)
            .isInstanceOfSatisfying(
                BusinessException.class,
                exception ->
                    assertThat(exception.errorCode())
                        .isEqualTo(NewsErrorCode.NEWS_IMAGE_GENERATION_NOT_ALLOWED));
        verify(storage).delete(UPLOADED);
        assertThat(saved.getImageUrl()).isEqualTo(OLD_IMAGE);
      } else {
        assertThat(failure).isNull();
        assertThat(saved.getImageUrl()).isEqualTo(UPLOADED.publicUrl());
        if (action.equals("PUBLISH")) {
          assertThat(saved.getStatus()).isEqualTo(NewsStatus.PUBLISHED);
          assertThat(saved.getPublishedAt()).isNotNull();
        }
        verify(storage).deleteIfManaged(OLD_IMAGE);
      }
      assertThat(uploadInTransaction).isFalse();
    } finally {
      resume.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void deletionRollbackKeepsImageAndNews() {
    Long id = draft();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              service.delete(id);
              verify(storage, never()).deleteIfManaged(any());
              status.setRollbackOnly();
            });
    assertThat(news.findById(id).orElseThrow().getStatus()).isEqualTo(NewsStatus.DRAFT);
    verify(storage, never()).deleteIfManaged(any());
  }

  @Test
  void deletionCleansImageOnlyAfterCommit() {
    Long id = draft();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              service.delete(id);
              verify(storage, never()).deleteIfManaged(any());
            });
    assertThat(news.findById(id).orElseThrow().getStatus()).isEqualTo(NewsStatus.DELETED);
    verify(storage).deleteIfManaged(OLD_IMAGE);
  }

  @Test
  void cleanupFailureDoesNotUndoCommittedDeletionOrFailRequest() {
    Long id = draft();
    doThrow(new IllegalStateException("storage unavailable"))
        .when(storage)
        .deleteIfManaged(OLD_IMAGE);
    assertThatCode(() -> service.delete(id)).doesNotThrowAnyException();
    assertThat(news.findById(id).orElseThrow().getStatus()).isEqualTo(NewsStatus.DELETED);
  }

  private Long draft() {
    return news.saveAndFlush(News.createDraft("제목", "본문", OLD_IMAGE, List.of(), Category.STOCK))
        .getId();
  }
}
