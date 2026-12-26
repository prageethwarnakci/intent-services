package com.intentplatform.intentdefinitionms.persistence;

import java.util.OptionalLong;

/**
 * Reads how long a cache entry has left, so {@code Cache-Control: max-age} of a cached answer can
 * be the time the entry has left. Empty when the entry has no time to live or the backend cannot
 * say.
 */
@FunctionalInterface
public interface CacheEntryTimeToLive {

  OptionalLong remainingMillis(String cacheName, String requestShape);
}
