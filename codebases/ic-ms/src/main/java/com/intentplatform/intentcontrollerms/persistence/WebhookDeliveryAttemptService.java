package com.intentplatform.intentcontrollerms.persistence;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Attempts delivery of a single outbox record and persists its outcome in its own transaction. Each
 * call must run in a transaction isolated from every other record's attempt (REQUIRES_NEW): an
 * already-delivered webhook's HTTP call is an irreversible side effect, so a persistence failure
 * for one record must not roll back the already-committed outcome of another record processed
 * earlier in the same relay batch.
 *
 * <p>CR-013: two IC MS replicas (or overlapping scheduler invocations) polling the same due-record
 * set could previously both send the same webhook before either persisted its outcome, since
 * neither claimed the row first. {@link #attemptDelivery} now claims the record (atomic conditional
 * UPDATE to {@code IN_PROGRESS}, see {@link WebhookDeliveryOutboxRecordRepository#claim}) before
 * ever calling the delivery sender; a caller that loses the claim never sends at all.
 */
@Service
public class WebhookDeliveryAttemptService {

  private static final Duration BASE_RETRY_DELAY = Duration.ofSeconds(30);
  private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(15);
  private static final int MAX_DELIVERY_ATTEMPTS = 3;

  private final WebhookDeliveryOutboxRecordRepository outboxRepository;
  private final WebhookDeliverySender deliverySender;
  private final Counter deliverySuccessCount;
  private final Counter deliveryFailureCount;

  public WebhookDeliveryAttemptService(
      WebhookDeliveryOutboxRecordRepository outboxRepository,
      WebhookDeliverySender deliverySender) {
    this(outboxRepository, deliverySender, new SimpleMeterRegistry());
  }

  @Autowired
  public WebhookDeliveryAttemptService(
      WebhookDeliveryOutboxRecordRepository outboxRepository,
      WebhookDeliverySender deliverySender,
      MeterRegistry meterRegistry) {
    this.outboxRepository = outboxRepository;
    this.deliverySender = deliverySender;
    this.deliverySuccessCount =
        Counter.builder("ic_ms_webhook_delivery_success_count").register(meterRegistry);
    this.deliveryFailureCount =
        Counter.builder("ic_ms_webhook_delivery_failure_count").register(meterRegistry);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void attemptDelivery(
      WebhookDeliveryOutboxRecord candidate, Instant now, Instant staleClaimCutoff) {
    int claimed =
        outboxRepository.claim(
            candidate.getRecordId(),
            WebhookDeliveryStatus.PENDING,
            WebhookDeliveryStatus.FAILED,
            WebhookDeliveryStatus.IN_PROGRESS,
            now,
            staleClaimCutoff);
    if (claimed == 0) {
      // Another worker already claimed (or has already delivered/rescheduled) this record since
      // the due-set was read; skip without ever calling the delivery sender, rather than racing
      // to persist an outcome afterwards.
      return;
    }
    WebhookDeliveryOutboxRecord record =
        outboxRepository.findById(candidate.getRecordId()).orElseThrow();
    try {
      WebhookDeliveryResult result =
          deliverySender.send(record.getCallbackUrl(), record.getPayloadBody());
      if (result.isSuccessful()) {
        record.markDelivered(now);
        record.setNextAttemptAt(null);
        outboxRepository.save(record);
        deliverySuccessCount.increment();
        return;
      }
      markFailed(record, now, "Callback returned HTTP " + result.statusCode());
    } catch (RuntimeException exception) {
      markFailed(
          record,
          now,
          exception.getMessage() == null
              ? exception.getClass().getSimpleName()
              : exception.getMessage());
    }
  }

  private void markFailed(WebhookDeliveryOutboxRecord record, Instant now, String error) {
    record.markAttempt(now, error);
    if (record.getAttemptCount() < MAX_DELIVERY_ATTEMPTS) {
      record.setNextAttemptAt(now.plus(nextBackoff(record.getAttemptCount())));
    } else {
      record.setNextAttemptAt(null);
    }
    outboxRepository.save(record);
    deliveryFailureCount.increment();
  }

  private Duration nextBackoff(int attemptCount) {
    long multiplier = Math.max(1L, 1L << Math.min(attemptCount - 1, 10));
    Duration candidate = BASE_RETRY_DELAY.multipliedBy(multiplier);
    return candidate.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : candidate;
  }
}
