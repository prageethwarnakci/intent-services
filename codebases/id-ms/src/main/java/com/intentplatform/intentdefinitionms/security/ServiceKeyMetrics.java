package com.intentplatform.intentdefinitionms.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The meters of the service signing key cache, its lookups and its reconciliation (ID MS Design
 * Brief, metrics). The failure counter counts every failed or throttled read of a key store,
 * whether a public key lookup or an alias read. The last-success gauge holds the time, in seconds
 * since the epoch, of the last complete reconciliation; it is zero until one completes, so an alert
 * on the time since the last success sees the series of a replica that never completes one.
 *
 * <p>The lookup gate (see {@link ServiceKeyLookupGate}) moves three more: a cache miss for every
 * token whose well-shaped {@code kid} is not in the cache (the key cache counts it for a token
 * whose {@code kid} a reconciliation set aside, as that token never reaches the gate); a rejected
 * {@code kid} for every token refused because the key store answered that its key does not exist or
 * may not be read, or because its {@code kid} is remembered for that answer; and a throttled lookup
 * for every lookup that a limit of ID MS refused before it started.
 */
public final class ServiceKeyMetrics {

  private final Counter lookupFailures;
  private final Counter cacheMisses;
  private final Counter rejectedKids;
  private final Counter throttledLookups;
  private final AtomicLong lastSuccessSeconds = new AtomicLong();

  public ServiceKeyMetrics(MeterRegistry registry) {
    lookupFailures =
        Counter.builder("id_ms_service_jwt_key_lookup_failure_count").register(registry);
    cacheMisses = Counter.builder("id_ms_service_jwt_key_cache_miss_count").register(registry);
    rejectedKids = Counter.builder("id_ms_service_jwt_key_rejected_kid_count").register(registry);
    throttledLookups =
        Counter.builder("id_ms_service_jwt_key_lookup_throttled_count").register(registry);
    Gauge.builder(
            "id_ms_service_jwt_key_reconciliation_last_success_seconds",
            lastSuccessSeconds,
            AtomicLong::get)
        .strongReference(true)
        .register(registry);
  }

  /** Counts one failed or throttled read of the key store. */
  public void recordLookupFailure() {
    lookupFailures.increment();
  }

  /** Counts one token whose {@code kid} was not in the key cache. */
  public void recordCacheMiss() {
    cacheMisses.increment();
  }

  /** Counts one token refused because its {@code kid} was rejected by the key store. */
  public void recordRejectedKid() {
    rejectedKids.increment();
  }

  /** Counts one lookup refused by a limit before it started. */
  public void recordLookupThrottled() {
    throttledLookups.increment();
  }

  /** Records the time of a complete reconciliation, in seconds since the epoch. */
  public void setLastSuccess(long epochSeconds) {
    lastSuccessSeconds.set(epochSeconds);
  }
}
