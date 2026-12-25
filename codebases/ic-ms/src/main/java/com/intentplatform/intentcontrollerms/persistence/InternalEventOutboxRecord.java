package com.intentplatform.intentcontrollerms.persistence;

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
@Table(name = "internal_event_outbox")
public class InternalEventOutboxRecord {

  @Id
  @Column(name = "record_id", nullable = false, length = 36)
  private String recordId;

  @Column(name = "event_type", nullable = false, length = 128)
  private String eventType;

  @Column(name = "aggregate_id", length = 128)
  private String aggregateId;

  @Column(name = "correlation_id", nullable = false, length = 128)
  private String correlationId;

  @Column(name = "payload_body", nullable = false, length = 65535)
  private String payloadBody;

  @Enumerated(EnumType.STRING)
  @Column(name = "publish_status", nullable = false, length = 16)
  private InternalEventOutboxStatus publishStatus;

  @Column(name = "attempt_count", nullable = false)
  private int attemptCount;

  @Column(name = "last_error", length = 2048)
  private String lastError;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "published_at")
  private Instant publishedAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  protected InternalEventOutboxRecord() {}

  public InternalEventOutboxRecord(
      String eventType, String aggregateId, String correlationId, String payloadBody) {
    this.eventType = Objects.requireNonNull(eventType, "eventType");
    this.aggregateId = aggregateId;
    this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
    this.payloadBody = Objects.requireNonNull(payloadBody, "payloadBody");
    this.publishStatus = InternalEventOutboxStatus.PENDING;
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
    if (publishStatus == null) {
      publishStatus = InternalEventOutboxStatus.PENDING;
    }
  }

  @PreUpdate
  void preUpdate() {
    updatedAt = Instant.now();
  }

  public String getRecordId() {
    return recordId;
  }

  public String getEventType() {
    return eventType;
  }

  public String getAggregateId() {
    return aggregateId;
  }

  public String getCorrelationId() {
    return correlationId;
  }

  public String getPayloadBody() {
    return payloadBody;
  }

  public InternalEventOutboxStatus getPublishStatus() {
    return publishStatus;
  }

  public int getAttemptCount() {
    return attemptCount;
  }

  public String getLastError() {
    return lastError;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getPublishedAt() {
    return publishedAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  void markPublished(Instant when) {
    this.publishStatus = InternalEventOutboxStatus.PUBLISHED;
    this.publishedAt = when;
    this.lastError = null;
  }

  void markFailed(String error) {
    this.attemptCount++;
    this.publishStatus = InternalEventOutboxStatus.FAILED;
    this.lastError = error;
  }
}
