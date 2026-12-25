package com.intentplatform.intentdefinitionms.persistence;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WebhookDeliveryOutboxRepository
    extends JpaRepository<WebhookDeliveryOutboxRecord, String> {

  long countByDeliveryStatus(WebhookDeliveryStatus deliveryStatus);

  /**
   * Selects due/reclaimable rows with {@code FOR UPDATE SKIP LOCKED} so a concurrent call from
   * another relay worker (a second Helm replica) skips any row this call has already locked, rather
   * than reading and later delivering the same row twice. The returned entities are
   * Hibernate-managed within the caller's transaction; the caller is expected to mark each one
   * claimed (see {@code WebhookDeliveryOutboxRecord#markClaimed}) before that transaction commits
   * and releases the row locks. Native query, not JPQL: locking + pagination ordering (LIMIT before
   * FOR UPDATE SKIP LOCKED) is exact SQL, not something to leave to translation.
   */
  @Query(
      value =
          """
            select * from webhook_delivery_outbox
            where delivery_status = :pending
               or (delivery_status = :failed and next_attempt_at is not null and next_attempt_at <= :now)
               or (delivery_status = :inFlight and claim_expires_at is not null and claim_expires_at <= :now)
            order by created_at asc
            limit :batchSize
            for update skip locked
            """,
      nativeQuery = true)
  List<WebhookDeliveryOutboxRecord> claimableDeliveries(
      @Param("pending") String pending,
      @Param("failed") String failed,
      @Param("inFlight") String inFlight,
      @Param("now") Instant now,
      @Param("batchSize") int batchSize);
}
