package com.intentplatform.intentcontrollerms.persistence;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * The cache work at the lifecycle moments (OpenSpec change {@code cache-refresh-at-lifecycle}, task
 * 2.5; ADR-019 rules 1, 2 and 14), at unit level: the branches of {@link IntentCacheRefresher}.
 */
class IntentCacheRefresherTest {

  private static final String INTENT_ID = "intent-1";

  private final IntentQueryService queryService = mock(IntentQueryService.class);
  private final IntentReadCache readCache = mock(IntentReadCache.class);
  private final IcMsMetricsService metrics = mock(IcMsMetricsService.class);
  private final IntentCacheRefresher refresher =
      new IntentCacheRefresher(queryService, readCache, metrics);

  @Test
  @DisplayName("ADR-019 rule 1: the refresh reads the source with no-cache, then removes the lists")
  void successReadsTheSourceThenRemovesTheLists() {
    refresher.refreshAfterLifecycleMoment(INTENT_ID);

    InOrder order = inOrder(queryService, readCache);
    order.verify(queryService).getIntent(INTENT_ID, null, true);
    order.verify(readCache).removeIntentLists();
    verifyNoInteractions(metrics);
    verify(readCache, never()).evictObject(any());
  }

  @Test
  @DisplayName("ADR-019 rule 2: an unknown Intent leaves the removal to the read and still clears")
  void notFoundDoesNothingMoreThanTheListRemoval() {
    when(queryService.getIntent(INTENT_ID, null, true))
        .thenThrow(new ResourceNotFoundException("NOT_FOUND", "no such intent"));

    refresher.refreshAfterLifecycleMoment(INTENT_ID);

    verify(readCache, never()).evictObject(any());
    verifyNoInteractions(metrics);
    verify(readCache).removeIntentLists();
  }

  @Test
  @DisplayName("ADR-019 rule 14: a failed source read is counted, the entry removed, lists removed")
  void otherFailureCountsRemovesTheEntryAndStillRemovesTheLists() {
    when(queryService.getIntent(INTENT_ID, null, true))
        .thenThrow(new IllegalStateException("database unavailable"));

    refresher.refreshAfterLifecycleMoment(INTENT_ID);

    verify(metrics).recordCacheRefreshSourceFailure();
    verify(readCache).evictObject(eq(IntentReadCache.intentKey(INTENT_ID)));
    verify(readCache).removeIntentLists();
  }
}
