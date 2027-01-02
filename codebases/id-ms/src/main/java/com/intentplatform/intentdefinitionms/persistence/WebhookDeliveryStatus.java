package com.intentplatform.intentdefinitionms.persistence;

public enum WebhookDeliveryStatus {
  PENDING,
  /**
   * Atomically claimed by one relay worker (see {@link
   * WebhookDeliveryOutboxRepository#claimDueDeliveries}) and not yet resolved to {@link #DELIVERED}
   * or {@link #FAILED}. If the claiming pod crashes before resolving it, the claim's lease expires
   * and the record becomes claimable again.
   */
  IN_FLIGHT,
  DELIVERED,
  FAILED
}
