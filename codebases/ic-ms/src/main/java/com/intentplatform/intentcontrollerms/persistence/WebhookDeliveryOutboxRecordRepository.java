package com.intentplatform.intentcontrollerms.persistence;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface WebhookDeliveryOutboxRecordRepository
    extends JpaRepository<WebhookDeliveryOutboxRecord, String> {

  Optional<WebhookDeliveryOutboxRecord> findByEventId(String eventId);

  List<WebhookDeliveryOutboxRecord> findByDeliveryStatusAndNextAttemptAtLessThanEqual(
      WebhookDeliveryStatus deliveryStatus, Instant cutoff);

  /**
   * CR-013: candidates a relay worker may attempt to claim. Includes {@code IN_PROGRESS} records
   * whose claim is older than {@code staleClaimCutoff} -- a worker that claimed a record and then
   * crashed or was killed before completing the attempt would otherwise leave it stuck forever,
   * since nothing else transitions it out of {@code IN_PROGRESS}.
   */
  @Query(
      """
            select record
            from WebhookDeliveryOutboxRecord record
            where record.deliveryStatus = :pending
               or (record.deliveryStatus = :failed and record.nextAttemptAt is not null and record.nextAttemptAt <= :now)
               or (record.deliveryStatus = :inProgress and record.updatedAt <= :staleClaimCutoff)
            order by record.createdAt asc
            """)
  List<WebhookDeliveryOutboxRecord> findDueDeliveries(
      @Param("pending") WebhookDeliveryStatus pending,
      @Param("failed") WebhookDeliveryStatus failed,
      @Param("inProgress") WebhookDeliveryStatus inProgress,
      @Param("now") Instant now,
      @Param("staleClaimCutoff") Instant staleClaimCutoff);

  /**
   * CR-013: atomically claims a single due record by transitioning it to {@code IN_PROGRESS},
   * conditional on it still being in a claimable state at the moment this UPDATE executes. The
   * row-level lock an UPDATE's WHERE clause implicitly takes is what actually prevents two
   * concurrent workers (different threads, different replicas) from both claiming the same record
   * -- unlike the read in {@link #findDueDeliveries}, which can return the same candidate to more
   * than one worker and relies entirely on this method to arbitrate. Returns the number of rows
   * updated: 1 if this caller won the claim, 0 if another worker already claimed it (or
   * delivered/rescheduled it) first.
   *
   * <p>{@code REQUIRES_NEW} is deliberate, not incidental: {@link
   * WebhookDeliveryAttemptService#attemptDelivery} calls this from inside its own already-open
   * {@code REQUIRES_NEW} transaction. Without forcing a nested transaction here, this UPDATE
   * wouldn't commit -- and its row lock wouldn't release -- until that outer transaction finishes
   * the delivery attempt and its own save(), so a losing concurrent claimant would block on the row
   * lock for as long as the winner's HTTP call takes instead of failing fast.
   */
  @Modifying
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Query(
      """
            update WebhookDeliveryOutboxRecord record
            set record.deliveryStatus = :inProgress, record.updatedAt = :now
            where record.recordId = :recordId
              and (
                record.deliveryStatus = :pending
                or (record.deliveryStatus = :failed and record.nextAttemptAt is not null and record.nextAttemptAt <= :now)
                or (record.deliveryStatus = :inProgress and record.updatedAt <= :staleClaimCutoff)
              )
            """)
  int claim(
      @Param("recordId") String recordId,
      @Param("pending") WebhookDeliveryStatus pending,
      @Param("failed") WebhookDeliveryStatus failed,
      @Param("inProgress") WebhookDeliveryStatus inProgress,
      @Param("now") Instant now,
      @Param("staleClaimCutoff") Instant staleClaimCutoff);
}
