package com.intentplatform.intentcontrollerms.persistence;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface InternalEventOutboxRecordRepository
    extends JpaRepository<InternalEventOutboxRecord, String> {

  List<InternalEventOutboxRecord> findByPublishStatus(InternalEventOutboxStatus publishStatus);

  long countByPublishStatus(InternalEventOutboxStatus publishStatus);

  List<InternalEventOutboxRecord> findByPublishStatusInOrderByCreatedAtAsc(
      List<InternalEventOutboxStatus> publishStatuses);

  /**
   * CR-013: candidates a relay worker may attempt to claim, including {@code IN_PROGRESS} records
   * whose claim is older than {@code staleClaimCutoff} -- see the equivalent method on {@code
   * WebhookDeliveryOutboxRecordRepository} for why a worker that crashed mid-attempt must not leave
   * a record stuck forever.
   */
  @Query(
      """
            select record
            from InternalEventOutboxRecord record
            where record.publishStatus = :pending
               or record.publishStatus = :failed
               or (record.publishStatus = :inProgress and record.updatedAt <= :staleClaimCutoff)
            order by record.createdAt asc
            """)
  List<InternalEventOutboxRecord> findDuePublications(
      @Param("pending") InternalEventOutboxStatus pending,
      @Param("failed") InternalEventOutboxStatus failed,
      @Param("inProgress") InternalEventOutboxStatus inProgress,
      @Param("staleClaimCutoff") Instant staleClaimCutoff);

  /**
   * CR-013: atomically claims a single due record by transitioning it to {@code IN_PROGRESS},
   * conditional on it still being in a claimable state at the moment this UPDATE executes -- see
   * the equivalent method on {@code WebhookDeliveryOutboxRecordRepository} for why the row-level
   * lock this UPDATE's WHERE clause implicitly takes is what actually arbitrates between concurrent
   * workers, not the read in {@link #findDuePublications}. Returns the number of rows updated: 1 if
   * this caller won the claim, 0 if another worker already claimed it first.
   *
   * <p>{@code REQUIRES_NEW} for the same reason as the equivalent method on {@code
   * WebhookDeliveryOutboxRecordRepository}: a caller that runs this from inside an already-open
   * ambient transaction must have it commit -- and release its row lock -- immediately, not defer
   * that until whatever the ambient transaction does next finishes.
   */
  @Modifying
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Query(
      """
            update InternalEventOutboxRecord record
            set record.publishStatus = :inProgress, record.updatedAt = :now
            where record.recordId = :recordId
              and (
                record.publishStatus = :pending
                or record.publishStatus = :failed
                or (record.publishStatus = :inProgress and record.updatedAt <= :staleClaimCutoff)
              )
            """)
  int claim(
      @Param("recordId") String recordId,
      @Param("pending") InternalEventOutboxStatus pending,
      @Param("failed") InternalEventOutboxStatus failed,
      @Param("inProgress") InternalEventOutboxStatus inProgress,
      @Param("now") Instant now,
      @Param("staleClaimCutoff") Instant staleClaimCutoff);
}
