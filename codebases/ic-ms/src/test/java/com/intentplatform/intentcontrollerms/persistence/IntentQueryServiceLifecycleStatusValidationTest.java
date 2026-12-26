package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import org.junit.jupiter.api.Test;

/**
 * IC-AC-017: an unknown {@code lifecycleStatus} list filter is rejected as a client error at the
 * top of {@code listIntents}, before the cache key is built, so an invalid value never reaches the
 * read cache or the database.
 */
class IntentQueryServiceLifecycleStatusValidationTest {

  private final IntentRecordRepository repository = mock(IntentRecordRepository.class);
  private final IntentReadCache cache = mock(IntentReadCache.class);
  private final IcMsMetricsService metrics = mock(IcMsMetricsService.class);
  private final IntentQueryService queryService =
      new IntentQueryService(repository, cache, new ObjectMapper(), metrics);

  @Test
  void anUnknownLifecycleStatusIsRejectedBeforeTheCacheOrTheRepositoryIsTouched() {
    assertThatThrownBy(
            () -> queryService.listIntents(0, 20, "NOT-A-STATUS", null, null, null, false))
        .isInstanceOf(ServiceException.class)
        .hasMessage("Unsupported lifecycleStatus filter: NOT-A-STATUS");

    verifyNoInteractions(cache, repository);
  }

  @Test
  void aPaddedUnknownLifecycleStatusIsRejectedBeforeTheCacheOrTheRepositoryIsTouched() {
    assertThatThrownBy(
            () -> queryService.listIntents(0, 20, " NOT-A-STATUS ", null, null, null, false))
        .isInstanceOf(ServiceException.class);

    verifyNoInteractions(cache, repository);
  }
}
