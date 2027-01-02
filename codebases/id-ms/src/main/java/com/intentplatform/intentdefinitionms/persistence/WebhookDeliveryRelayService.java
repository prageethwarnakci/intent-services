package com.intentplatform.intentdefinitionms.persistence;

import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class WebhookDeliveryRelayService {

  private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryRelayService.class);

  private final WebhookDeliveryClaimService claimService;
  private final WebhookDeliveryAttemptService attemptService;

  public WebhookDeliveryRelayService(
      WebhookDeliveryClaimService claimService, WebhookDeliveryAttemptService attemptService) {
    this.claimService = claimService;
    this.attemptService = attemptService;
  }

  @Scheduled(fixedDelayString = "${webhook.delivery.relay-delay-ms:30000}")
  public void relayDueDeliveries() {
    relayDueDeliveries(Instant.now());
  }

  void relayDueDeliveries(Instant now) {
    // claimService is a separate bean, called through its own Spring proxy -- not a
    // self-invocation -- so @Transactional on claimDueDeliveries() actually applies. See
    // WebhookDeliveryClaimService's javadoc for why that separation is required, not incidental.
    List<WebhookDeliveryOutboxRecord> claimed = claimService.claimDueDeliveries(now);
    for (WebhookDeliveryOutboxRecord record : claimed) {
      try {
        attemptService.attemptDelivery(record, now);
      } catch (RuntimeException exception) {
        // The failing record's own transaction has already rolled back; every other record in
        // this batch was committed independently and is unaffected. Continue the batch instead
        // of letting one persistence failure abort the remaining due deliveries; the failed
        // record is simply picked up again on the next scheduled relay.
        log.warn(
            "Failed to persist delivery outcome for outbox record {}; it will be reconsidered on"
                + " the next relay cycle",
            record.getRecordId(),
            exception);
      }
    }
  }
}
