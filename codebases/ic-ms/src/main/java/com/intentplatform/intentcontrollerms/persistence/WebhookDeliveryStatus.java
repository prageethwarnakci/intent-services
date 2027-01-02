package com.intentplatform.intentcontrollerms.persistence;

public enum WebhookDeliveryStatus {
  PENDING,
  /**
   * CR-013: a relay worker has claimed this record (see {@code
   * WebhookDeliveryOutboxRecordRepository#claim}) and is attempting delivery. Transient -- a record
   * should only be seen in this state briefly, for the duration of one delivery attempt.
   */
  IN_PROGRESS,
  DELIVERED,
  FAILED
}
