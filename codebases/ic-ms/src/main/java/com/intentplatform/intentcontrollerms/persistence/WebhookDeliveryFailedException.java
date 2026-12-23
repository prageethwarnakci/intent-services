package com.intentplatform.intentcontrollerms.persistence;

/**
 * Represents a remote failure of a webhook callback delivery attempt: a connection failure,
 * timeout, delivery-time callback-host revalidation rejection, HTTP 429, or HTTP 5xx response. Per
 * ADR-001 these count as circuit-breaker failures and are eligible for the outbox's own bounded
 * retry. A validated client/business failure (HTTP 4xx other than 429) is not represented by this
 * exception — it is returned as an ordinary {@link WebhookDeliveryResult} instead, since ADR-001
 * requires such failures to not open the breaker and to not be retried.
 */
public class WebhookDeliveryFailedException extends RuntimeException {

  public WebhookDeliveryFailedException(String message) {
    super(message);
  }

  public WebhookDeliveryFailedException(String message, Throwable cause) {
    super(message, cause);
  }
}
