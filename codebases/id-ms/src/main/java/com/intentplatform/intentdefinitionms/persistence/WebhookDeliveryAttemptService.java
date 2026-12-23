package com.intentplatform.intentdefinitionms.persistence;

import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Attempts delivery of a single outbox record and persists its outcome in its own transaction. Each
 * call must run in a transaction isolated from every other record's attempt (REQUIRES_NEW): an
 * already-delivered webhook's HTTP call is an irreversible side effect, so a persistence failure
 * for one record must not roll back the already-committed outcome of another record processed
 * earlier in the same relay batch.
 */
@Service
public class WebhookDeliveryAttemptService {

  private static final Duration BASE_RETRY_DELAY = Duration.ofSeconds(30);
  private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(15);
  private static final int MAX_DELIVERY_ATTEMPTS = 3;

  private final WebhookDeliveryOutboxRepository outboxRepository;
  private final WebhookDeliverySender deliverySender;
  private final IdMsMetricsService metricsService;

  public WebhookDeliveryAttemptService(
      WebhookDeliveryOutboxRepository outboxRepository,
      WebhookDeliverySender deliverySender,
      IdMsMetricsService metricsService) {
    this.outboxRepository = outboxRepository;
    this.deliverySender = deliverySender;
    this.metricsService = metricsService;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void attemptDelivery(WebhookDeliveryOutboxRecord record, Instant now) {
    try {
      WebhookDeliveryResult result =
          deliverySender.send(record.getCallbackUrl(), record.getPayloadBody());
      if (result.isSuccessful()) {
        record.markDelivered(now);
        record.setNextAttemptAt(null);
        outboxRepository.save(record);
        return;
      }
      // Only a validated client/business failure (HTTP 4xx other than 429) reaches this branch;
      // 429/5xx/connection failures are thrown by the sender as WebhookDeliveryFailedException.
      // Per ADR-001 a 4xx (other than 429) must not be retried.
      markTerminallyFailed(record, now, "Callback returned HTTP " + result.statusCode());
    } catch (RuntimeException exception) {
      markFailed(
          record,
          now,
          exception.getMessage() == null
              ? exception.getClass().getSimpleName()
              : exception.getMessage());
    }
  }

  private void markTerminallyFailed(WebhookDeliveryOutboxRecord record, Instant now, String error) {
    record.markAttempt(now, error);
    metricsService.recordWebhookDeliveryFailure();
    record.setNextAttemptAt(null);
    outboxRepository.save(record);
  }

  private void markFailed(WebhookDeliveryOutboxRecord record, Instant now, String error) {
    record.markAttempt(now, error);
    metricsService.recordWebhookDeliveryFailure();
    if (record.getAttemptCount() < MAX_DELIVERY_ATTEMPTS) {
      record.setNextAttemptAt(now.plus(nextBackoff(record.getAttemptCount())));
      metricsService.recordWebhookDeliveryRetry();
    } else {
      record.setNextAttemptAt(null);
    }
    outboxRepository.save(record);
  }

  private Duration nextBackoff(int attemptCount) {
    long multiplier = Math.max(1L, 1L << Math.min(attemptCount - 1, 10));
    Duration candidate = BASE_RETRY_DELAY.multipliedBy(multiplier);
    return candidate.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : candidate;
  }
}
