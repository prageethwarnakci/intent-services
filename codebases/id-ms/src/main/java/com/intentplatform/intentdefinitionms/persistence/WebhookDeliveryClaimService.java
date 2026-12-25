package com.intentplatform.intentdefinitionms.persistence;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claims due/reclaimable outbox rows in its own transaction, isolated in a separate bean from
 * {@link WebhookDeliveryRelayService} on purpose: Spring's {@code @Transactional} proxy only
 * applies to calls that arrive from <em>outside</em> the bean. A same-class call (self-invocation)
 * bypasses the proxy entirely, so {@code @Transactional} on a method a sibling method in the same
 * class calls directly has no effect -- the {@code FOR UPDATE SKIP LOCKED} query's transaction (and
 * therefore its row locks) would close as soon as the repository call returns, and the subsequent
 * {@code markClaimed} mutations would never be flushed to the database at all, since nothing
 * remains open to dirty-check and commit them.
 */
@Service
public class WebhookDeliveryClaimService {

  private static final int BATCH_SIZE = 50;

  /**
   * How long a claim is valid before another relay worker may reclaim the row. Generous relative to
   * a single delivery attempt's ~10s HTTP timeout plus DB round trip, so a claim only expires this
   * way if the claiming pod actually crashed or was killed mid-attempt.
   */
  private static final Duration CLAIM_LEASE = Duration.ofMinutes(2);

  private final WebhookDeliveryOutboxRepository outboxRepository;

  public WebhookDeliveryClaimService(WebhookDeliveryOutboxRepository outboxRepository) {
    this.outboxRepository = outboxRepository;
  }

  /**
   * Claims due/reclaimable rows and commits the claim (releasing the {@code FOR UPDATE SKIP LOCKED}
   * row locks) before this method returns, so the actual HTTP delivery attempts run by the caller
   * never run while holding a database row lock. Multiple relay workers (Helm replicas) calling
   * this concurrently each see only the rows the others haven't already locked, so no row is ever
   * claimed -- and therefore delivered -- by two workers at once.
   */
  @Transactional
  public List<WebhookDeliveryOutboxRecord> claimDueDeliveries(Instant now) {
    List<WebhookDeliveryOutboxRecord> claimable =
        outboxRepository.claimableDeliveries(
            WebhookDeliveryStatus.PENDING.name(),
            WebhookDeliveryStatus.FAILED.name(),
            WebhookDeliveryStatus.IN_FLIGHT.name(),
            now,
            BATCH_SIZE);
    Instant leaseExpiresAt = now.plus(CLAIM_LEASE);
    claimable.forEach(record -> record.markClaimed(leaseExpiresAt));
    return claimable;
  }
}
