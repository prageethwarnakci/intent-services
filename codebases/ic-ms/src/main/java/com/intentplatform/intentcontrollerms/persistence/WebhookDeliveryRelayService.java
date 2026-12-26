package com.intentplatform.intentcontrollerms.persistence;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Delivers pending hub notifications by HTTP POST to subscriber callback URLs, with bounded
 * exponential-backoff retry through the local webhook delivery outbox, per
 * ic-ms/ic_ms_specification.md section 12.6. This is a separate delivery path from {@link
 * InternalEventOutboxRelayService}: Kafka/CloudEvents headers are not used here.
 */
@Service
public class WebhookDeliveryRelayService {

  private static final Logger LOG = LoggerFactory.getLogger(WebhookDeliveryRelayService.class);

  /**
   * CR-013: how long a claim (see {@link WebhookDeliveryAttemptService#attemptDelivery}) may remain
   * {@code IN_PROGRESS} before another worker is allowed to reclaim it. Must comfortably exceed how
   * long a single delivery attempt can realistically take -- including the delivery sender's own
   * request timeout -- so a still-in-flight attempt is never reclaimed out from under itself;
   * exists so a worker that claimed a record and then crashed doesn't leave it stuck forever.
   */
  private static final Duration CLAIM_STALENESS = Duration.ofMinutes(2);

  private final WebhookDeliveryOutboxRecordRepository outboxRepository;
  private final WebhookDeliveryAttemptService attemptService;

  public WebhookDeliveryRelayService(
      WebhookDeliveryOutboxRecordRepository outboxRepository,
      WebhookDeliveryAttemptService attemptService) {
    this.outboxRepository = outboxRepository;
    this.attemptService = attemptService;
  }

  // fixedDelayString alone only bounds the gap between the end of one execution and the start of
  // the next; Spring still runs the first execution at startup with its default zero initial
  // delay regardless of that value. An explicit initialDelayString tied to the same property is
  // required so raising fixed-delay-ms (see src/test/resources/application.yml) also pushes out
  // the very first firing -- otherwise a @SpringBootTest context that starts its own scheduler
  // can still have this fire once, immediately, racing an early test method's own PENDING outbox
  // insert on CI-runner thread-scheduling delay.
  @Scheduled(
      fixedDelayString = "${intent.hub.relay.fixed-delay-ms:30000}",
      initialDelayString = "${intent.hub.relay.fixed-delay-ms:30000}")
  public void relayDueDeliveries() {
    relayDueDeliveries(Instant.now());
  }

  void relayDueDeliveries(Instant now) {
    Instant staleClaimCutoff = now.minus(CLAIM_STALENESS);
    List<WebhookDeliveryOutboxRecord> dueDeliveries =
        outboxRepository.findDueDeliveries(
            WebhookDeliveryStatus.PENDING,
            WebhookDeliveryStatus.FAILED,
            WebhookDeliveryStatus.IN_PROGRESS,
            now,
            staleClaimCutoff);
    for (WebhookDeliveryOutboxRecord record : dueDeliveries) {
      try {
        attemptService.attemptDelivery(record, now, staleClaimCutoff);
      } catch (RuntimeException exception) {
        // The failing record's own transaction has already rolled back; every other record in
        // this batch was committed independently and is unaffected. Continue the batch instead
        // of letting one persistence failure abort the remaining due deliveries; the failed
        // record is simply picked up again on the next scheduled relay.
        LOG.warn(
            "Failed to persist delivery outcome for outbox record {}; it will be reconsidered on"
                + " the next relay cycle",
            record.getRecordId(),
            exception);
      }
    }
  }
}
