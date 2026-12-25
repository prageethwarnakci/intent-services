package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.error.ValidationFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * IC-AC-018: a list window whose {@code offset + limit} exceeds 5000 is rejected (not clamped) with
 * {@code WINDOW_INVALID} at the top of {@code listIntents}, before the cache key is built, so a
 * rejected window never reaches the read cache or the database.
 */
class IntentQueryServiceWindowValidationTest {

  private final IntentRecordRepository repository = mock(IntentRecordRepository.class);
  private final IntentReadCache cache = mock(IntentReadCache.class);
  private final IcMsMetricsService metrics = mock(IcMsMetricsService.class);
  private final IntentQueryService queryService =
      new IntentQueryService(repository, cache, new ObjectMapper(), metrics);

  @ParameterizedTest
  @CsvSource({
    "0,5001",
    "1,5000",
    "5001,1",
    "1,2147483647",
    "0,2147483647",
    "2147483647,2147483647"
  })
  void anOverCapWindowIsRejectedBeforeTheCacheOrTheRepositoryIsTouched(int offset, int limit) {
    assertThatThrownBy(() -> queryService.listIntents(offset, limit, null, null, null, null, false))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessage("offset + limit must not exceed 5000 combined")
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("WINDOW_INVALID"));

    verifyNoInteractions(cache, repository);
  }

  @Test
  void anOverCapWindowIsRejectedOnTheCachedPathToo() {
    assertThatThrownBy(() -> queryService.listIntents(0, 5001, null, null, null, null, true))
        .isInstanceOf(ValidationFailedException.class);

    verifyNoInteractions(cache, repository);
  }

  @Test
  void theOffsetAndLimitChecksStillComeBeforeTheWindowCheck() {
    assertThatThrownBy(() -> queryService.listIntents(-1, 5001, null, null, null, null, false))
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("OFFSET_INVALID"));
    assertThatThrownBy(() -> queryService.listIntents(5001, 0, null, null, null, null, false))
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("LIMIT_INVALID"));
  }

  @Test
  void aWindowOfExactlyTheCapIsNotRejectedAsAWindow() {
    assertThatCode(() -> queryService.listIntents(0, 5000, null, null, null, null, false))
        .satisfies(
            ex -> {
              if (ex != null) {
                assertThat(ex).isNotInstanceOf(ValidationFailedException.class);
              }
            });
  }
}
