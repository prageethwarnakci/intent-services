package com.intentplatform.intentcontrollerms.persistence;

public enum InternalEventOutboxStatus {
  PENDING,
  /**
   * CR-013: a relay worker has claimed this record (see {@code
   * InternalEventOutboxRecordRepository#claim}) and is attempting to publish it. Transient -- a
   * record should only be seen in this state briefly, for the duration of one publish attempt.
   */
  IN_PROGRESS,
  PUBLISHED,
  FAILED
}
