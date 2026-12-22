package com.intentplatform.intentcontrollerms.persistence;

import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import org.springframework.stereotype.Service;

/**
 * The cache work at the two lifecycle moments (ADR-019): an Intent is submitted (create, replace or
 * patch with {@code submit: true}) or terminated. It runs after the database transaction of the
 * write has committed and before the response is built, so the entry it stores is the committed
 * state.
 *
 * <p>The Intent entry is refreshed through the read a {@code no-cache} request runs, and then the
 * cached Intent list entries are removed. IntentReport lists and single reports get no cache work.
 * Nothing here throws: the write has already committed, and the cache is a copy that expires on its
 * own time to live.
 */
@Service
public class IntentCacheRefresher {

  private final IntentQueryService queryService;
  private final IntentReadCache readCache;
  private final IcMsMetricsService metricsService;

  public IntentCacheRefresher(
      IntentQueryService queryService,
      IntentReadCache readCache,
      IcMsMetricsService metricsService) {
    this.queryService = queryService;
    this.readCache = readCache;
    this.metricsService = metricsService;
  }

  public void refreshAfterLifecycleMoment(String intentId) {
    try {
      queryService.getIntent(intentId, null, true);
    } catch (ResourceNotFoundException notFound) {
      // The source has nothing: the no-cache read has already removed the entry.
    } catch (RuntimeException sourceFailure) {
      // A stale entry must not outlive a refresh that could not read the source.
      metricsService.recordCacheRefreshSourceFailure();
      readCache.evictObject(IntentReadCache.intentKey(intentId));
    }
    readCache.removeIntentLists();
  }
}
