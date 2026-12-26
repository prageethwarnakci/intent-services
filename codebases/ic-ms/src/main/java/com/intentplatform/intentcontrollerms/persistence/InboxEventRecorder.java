package com.intentplatform.intentcontrollerms.persistence;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Records an inbound event's receipt. {@link #recordIfNew} runs inside its caller's ambient
 * transaction (deliberately no {@code REQUIRES_NEW}/independent transaction here): the receipt row
 * must become durable atomically with the projection side effects the caller applies afterward, so
 * that a downstream failure rolls back the receipt too and leaves the event eligible for Kafka
 * redelivery, instead of the event being permanently marked handled with none of its effects
 * applied. (An earlier version of this class ran the insert in a separate {@code REQUIRES_NEW}
 * transaction specifically to keep a genuine duplicate's constraint-violation failure from dooming
 * the caller's transaction; that was found to trade a rarer race-duplicate bug for a more damaging
 * silent-drop-on-failure bug -- see the id-controller-ms cross-agent review record for CR-005.)
 *
 * <p>A duplicate {@code event_id} insert fails the primary-key constraint and throws {@link
 * DataIntegrityViolationException}. {@link #recordIfNew} does not catch it: once the flush fails,
 * the ambient transaction is marked rollback-only, so the exception must propagate out through the
 * caller's own {@code @Transactional} boundary so Spring's transaction interceptor performs the
 * rollback (attempting to catch-and-continue here would instead throw {@code
 * UnexpectedRollbackException} at commit). The caller's caller (the Kafka listener) is the one that
 * distinguishes "duplicate, safe to ack" from "real failure, let Kafka redeliver," since only it
 * runs after this (now fully rolled back) transaction has returned control.
 */
@Service
public class InboxEventRecorder {

  private final InboxEventRecordRepository inboxEventRepository;

  public InboxEventRecorder(InboxEventRecordRepository inboxEventRepository) {
    this.inboxEventRepository = inboxEventRepository;
  }

  /**
   * Records the event's receipt, or throws {@link DataIntegrityViolationException} if a concurrent
   * delivery of the same {@code eventId} raced past the caller's pre-check and already recorded it.
   * See the class javadoc for why this must run in the caller's own transaction.
   */
  public void recordIfNew(String eventId, String eventType, String payloadJson) {
    inboxEventRepository.saveAndFlush(new InboxEventRecord(eventId, eventType, payloadJson));
  }
}
