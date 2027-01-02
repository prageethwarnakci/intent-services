package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "webhook_delivery_outbox")
public class WebhookDeliveryOutboxRecord {

  @Id
  @Column(name = "record_id", nullable = false, length = 36)
  private String recordId;

  @Column(name = "subscription_id", nullable = false, length = 128)
  private String subscriptionId;

  @Column(name = "event_id", nullable = false, unique = true, length = 128)
  private String eventId;

  @Column(name = "event_type", nullable = false, length = 128)
  private String eventType;

  @Column(name = "callback_url", nullable = false, length = 1024)
  private String callbackUrl;

  @Enumerated(EnumType.STRING)
  @Column(name = "delivery_status", nullable = false, length = 16)
  private WebhookDeliveryStatus deliveryStatus;

  @Column(name = "attempt_count", nullable = false)
  private int attemptCount;

  @Column(name = "last_error", length = 2048)
  private String lastError;

  @Column(name = "next_attempt_at")
  private Instant nextAttemptAt;

  @Column(name = "last_attempt_at")
  private Instant lastAttemptAt;

  @Column(name = "delivered_at")
  private Instant deliveredAt;

  @Column(name = "claim_expires_at")
  private Instant claimExpiresAt;

  @Column(name = "payload_body", nullable = false, length = 65535)
  private String payloadBody;

  @Column(name = "correlation_id", nullable = false, length = 128)
  private String correlationId;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  protected WebhookDeliveryOutboxRecord() {}

  public WebhookDeliveryOutboxRecord(
      String subscriptionId,
      String eventId,
      String eventType,
      String callbackUrl,
      String correlationId,
      String payloadBody) {
    this.subscriptionId = Objects.requireNonNull(subscriptionId, "subscriptionId");
    this.eventId = Objects.requireNonNull(eventId, "eventId");
    this.eventType = Objects.requireNonNull(eventType, "eventType");
    this.callbackUrl = Objects.requireNonNull(callbackUrl, "callbackUrl");
    this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
    this.payloadBody = Objects.requireNonNull(payloadBody, "payloadBody");
    this.deliveryStatus = WebhookDeliveryStatus.PENDING;
  }

  @PrePersist
  void prePersist() {
    Instant now = Instant.now();
    if (recordId == null || recordId.isBlank()) {
      recordId = UUID.randomUUID().toString();
    }
    if (createdAt == null) {
      createdAt = now;
    }
    updatedAt = now;
    if (deliveryStatus == null) {
      deliveryStatus = WebhookDeliveryStatus.PENDING;
    }
    if (correlationId == null || correlationId.isBlank()) {
      correlationId = "unknown";
    }
  }

  @PreUpdate
  void preUpdate() {
    updatedAt = Instant.now();
  }

  public String getRecordId() {
    return recordId;
  }

  public String getSubscriptionId() {
    return subscriptionId;
  }

  public String getEventId() {
    return eventId;
  }

  public String getEventType() {
    return eventType;
  }

  public String getCallbackUrl() {
    return callbackUrl;
  }

  public WebhookDeliveryStatus getDeliveryStatus() {
    return deliveryStatus;
  }

  public int getAttemptCount() {
    return attemptCount;
  }

  public String getLastError() {
    return lastError;
  }

  public Instant getNextAttemptAt() {
    return nextAttemptAt;
  }

  public Instant getLastAttemptAt() {
    return lastAttemptAt;
  }

  public Instant getDeliveredAt() {
    return deliveredAt;
  }

  public Instant getClaimExpiresAt() {
    return claimExpiresAt;
  }

  public String getPayloadBody() {
    return payloadBody;
  }

  public String getCorrelationId() {
    return correlationId;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  void markClaimed(Instant claimExpiresAt) {
    this.deliveryStatus = WebhookDeliveryStatus.IN_FLIGHT;
    this.claimExpiresAt = claimExpiresAt;
  }

  void markAttempt(Instant when, String error) {
    this.attemptCount++;
    this.lastAttemptAt = when;
    this.lastError = error;
    this.deliveryStatus = WebhookDeliveryStatus.FAILED;
    this.claimExpiresAt = null;
  }

  void markDelivered(Instant when) {
    this.deliveredAt = when;
    this.deliveryStatus = WebhookDeliveryStatus.DELIVERED;
    this.lastError = null;
    this.claimExpiresAt = null;
  }

  void setNextAttemptAt(Instant nextAttemptAt) {
    this.nextAttemptAt = nextAttemptAt;
  }

  void setPayloadBody(String payloadBody) {
    this.payloadBody = payloadBody;
  }
}
