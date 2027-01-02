package com.intentplatform.intentdefinitionms.persistence;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

@Service
public class IdMsMetricsService {

  private final Counter createCount;
  private final Counter updateCount;
  private final Counter patchCount;
  private final Counter activationCount;
  private final Counter retirementCount;
  private final Counter deleteCount;
  private final Counter getCount;
  private final Counter listCount;
  private final Counter validationFailureCount;
  private final Counter dbErrorCount;
  private final Counter dbCircuitBreakerOpenCount;
  private final Counter cacheHitCount;
  private final Counter cacheMissCount;
  private final Counter cacheBypassCount;
  private final Counter cacheReadFailureCount;
  private final Counter cacheWriteFailureCount;
  private final Counter cacheInvalidationFailureCount;
  private final Counter cacheRefreshSourceFailureCount;
  private final Counter cacheEvictionFailureCount;
  private final Counter webhookOutboxFailureCount;
  private final Counter webhookDeliveryFailureCount;
  private final Counter webhookDeliveryRetryCount;

  public IdMsMetricsService(
      MeterRegistry meterRegistry, WebhookDeliveryOutboxRepository outboxRepository) {
    this.createCount = Counter.builder("intent_specification_create_count").register(meterRegistry);
    this.updateCount = Counter.builder("intent_specification_update_count").register(meterRegistry);
    this.patchCount = Counter.builder("intent_specification_patch_count").register(meterRegistry);
    this.activationCount =
        Counter.builder("intent_specification_activation_count").register(meterRegistry);
    this.retirementCount =
        Counter.builder("intent_specification_retirement_count").register(meterRegistry);
    this.deleteCount = Counter.builder("intent_specification_delete_count").register(meterRegistry);
    this.getCount = Counter.builder("intent_specification_get_count").register(meterRegistry);
    this.listCount = Counter.builder("intent_specification_list_count").register(meterRegistry);
    this.validationFailureCount =
        Counter.builder("intent_specification_validation_failure_count").register(meterRegistry);
    this.dbErrorCount = Counter.builder("id_ms_db_error_count").register(meterRegistry);
    this.dbCircuitBreakerOpenCount =
        Counter.builder("id_ms_db_circuit_breaker_open_count").register(meterRegistry);
    this.cacheHitCount = Counter.builder("id_ms_cache_hit_count").register(meterRegistry);
    this.cacheMissCount = Counter.builder("id_ms_cache_miss_count").register(meterRegistry);
    this.cacheBypassCount = Counter.builder("id_ms_cache_bypass_count").register(meterRegistry);
    this.cacheReadFailureCount =
        Counter.builder("id_ms_cache_read_failure_count").register(meterRegistry);
    this.cacheWriteFailureCount =
        Counter.builder("id_ms_cache_write_failure_count").register(meterRegistry);
    this.cacheInvalidationFailureCount =
        Counter.builder("id_ms_cache_invalidation_failure_count").register(meterRegistry);
    this.cacheRefreshSourceFailureCount =
        Counter.builder("id_ms_cache_refresh_source_failure_count").register(meterRegistry);
    this.cacheEvictionFailureCount =
        Counter.builder("id_ms_cache_eviction_failure_count").register(meterRegistry);
    this.webhookOutboxFailureCount =
        Counter.builder("id_ms_webhook_delivery_outbox_failure_count").register(meterRegistry);
    this.webhookDeliveryFailureCount =
        Counter.builder("id_ms_webhook_delivery_failure_count").register(meterRegistry);
    this.webhookDeliveryRetryCount =
        Counter.builder("id_ms_webhook_delivery_retry_count").register(meterRegistry);
    Gauge.builder(
            "id_ms_webhook_delivery_pending_count",
            outboxRepository,
            repository -> repository.countByDeliveryStatus(WebhookDeliveryStatus.PENDING))
        .description("Webhook outbox rows in PENDING status, not yet claimed by a relay worker.")
        .register(meterRegistry);
    Gauge.builder(
            "id_ms_webhook_delivery_in_flight_count",
            outboxRepository,
            repository -> repository.countByDeliveryStatus(WebhookDeliveryStatus.IN_FLIGHT))
        .description(
            "Webhook outbox rows in IN_FLIGHT status, claimed by a relay worker and awaiting"
                + " delivery outcome or lease expiry. Total undelivered backlog is this gauge plus"
                + " id_ms_webhook_delivery_pending_count.")
        .register(meterRegistry);
  }

  public void recordCreate() {
    createCount.increment();
  }

  public void recordUpdate() {
    updateCount.increment();
  }

  public void recordPatch() {
    patchCount.increment();
  }

  public void recordActivation() {
    activationCount.increment();
  }

  public void recordRetirement() {
    retirementCount.increment();
  }

  public void recordDelete() {
    deleteCount.increment();
  }

  public void recordGet() {
    getCount.increment();
  }

  public void recordList() {
    listCount.increment();
  }

  public void recordValidationFailure() {
    validationFailureCount.increment();
  }

  public void recordDbError() {
    dbErrorCount.increment();
  }

  public void recordDbCircuitBreakerOpen() {
    dbCircuitBreakerOpenCount.increment();
  }

  public void recordCacheHit() {
    cacheHitCount.increment();
  }

  public void recordCacheMiss() {
    cacheMissCount.increment();
  }

  public void recordCacheBypass() {
    cacheBypassCount.increment();
  }

  public void recordCacheReadFailure() {
    cacheReadFailureCount.increment();
  }

  public void recordCacheWriteFailure() {
    cacheWriteFailureCount.increment();
  }

  public void recordCacheInvalidationFailure() {
    cacheInvalidationFailureCount.increment();
  }

  public void recordCacheRefreshSourceFailure() {
    cacheRefreshSourceFailureCount.increment();
  }

  public void recordCacheEvictionFailure() {
    cacheEvictionFailureCount.increment();
  }

  public void recordWebhookOutboxFailure() {
    webhookOutboxFailureCount.increment();
  }

  public void recordWebhookDeliveryFailure() {
    webhookDeliveryFailureCount.increment();
  }

  public void recordWebhookDeliveryRetry() {
    webhookDeliveryRetryCount.increment();
  }
}
