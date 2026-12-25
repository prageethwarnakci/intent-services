package com.intentplatform.intentcontrollerms.persistence;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

/**
 * CR-011: binds the domain-specific Micrometer meters ic_ms/ic_ms_specification.md section 2.7
 * requires, following the naming convention id-ms's {@code IdMsMetricsService} established
 * (Counter/Gauge, {@code ic_ms_} prefix) so the two services stay consistent for platform
 * observability.
 */
@Service
public class IcMsMetricsService {

  private final Counter admissionCount;
  private final Counter cacheHitCount;
  private final Counter cacheMissCount;
  private final Counter cacheBypassCount;
  private final Counter cacheReadFailureCount;
  private final Counter cacheWriteFailureCount;
  private final Counter cacheInvalidationFailureCount;
  private final Counter cacheRefreshSourceFailureCount;
  private final Counter cacheEvictionFailureCount;
  private final Counter idempotencySkipCount;

  public IcMsMetricsService(
      MeterRegistry meterRegistry,
      InternalEventOutboxRecordRepository internalEventOutboxRepository) {
    this.admissionCount = Counter.builder("ic_ms_admission_count").register(meterRegistry);
    this.cacheHitCount = Counter.builder("ic_ms_cache_hit_count").register(meterRegistry);
    this.cacheMissCount = Counter.builder("ic_ms_cache_miss_count").register(meterRegistry);
    this.cacheBypassCount = Counter.builder("ic_ms_cache_bypass_count").register(meterRegistry);
    this.cacheReadFailureCount =
        Counter.builder("ic_ms_cache_read_failure_count").register(meterRegistry);
    this.cacheWriteFailureCount =
        Counter.builder("ic_ms_cache_write_failure_count").register(meterRegistry);
    this.cacheInvalidationFailureCount =
        Counter.builder("ic_ms_cache_invalidation_failure_count").register(meterRegistry);
    this.cacheRefreshSourceFailureCount =
        Counter.builder("ic_ms_cache_refresh_source_failure_count").register(meterRegistry);
    this.cacheEvictionFailureCount =
        Counter.builder("ic_ms_cache_eviction_failure_count").register(meterRegistry);
    this.idempotencySkipCount =
        Counter.builder("ic_ms_idempotency_skip_count").register(meterRegistry);
    Gauge.builder(
            "ic_ms_internal_event_outbox_pending_count",
            internalEventOutboxRepository,
            repository -> repository.countByPublishStatus(InternalEventOutboxStatus.PENDING))
        .description("Internal event outbox rows in PENDING status, awaiting relay to Kafka.")
        .register(meterRegistry);
    Gauge.builder(
            "ic_ms_internal_event_outbox_failed_count",
            internalEventOutboxRepository,
            repository -> repository.countByPublishStatus(InternalEventOutboxStatus.FAILED))
        .description("Internal event outbox rows in FAILED status, awaiting relay retry.")
        .register(meterRegistry);
  }

  public void recordAdmission() {
    admissionCount.increment();
  }

  public void recordCacheHit() {
    cacheHitCount.increment();
  }

  public void recordCacheMiss() {
    cacheMissCount.increment();
  }

  /** A cache read or write skipped because the {@code ic-ms-redis-cache} breaker is open. */
  public void recordCacheBypass() {
    cacheBypassCount.increment();
  }

  public void recordCacheReadFailure() {
    cacheReadFailureCount.increment();
  }

  public void recordCacheWriteFailure() {
    cacheWriteFailureCount.increment();
  }

  /** A list removal or recovery clear that failed or was skipped. */
  public void recordCacheInvalidationFailure() {
    cacheInvalidationFailureCount.increment();
  }

  /** The source read of a lifecycle refresh failed, so the entry was removed instead. */
  public void recordCacheRefreshSourceFailure() {
    cacheRefreshSourceFailureCount.increment();
  }

  /** An entry removal that failed or was skipped. */
  public void recordCacheEvictionFailure() {
    cacheEvictionFailureCount.increment();
  }

  public void recordIdempotencySkip() {
    idempotencySkipCount.increment();
  }
}
