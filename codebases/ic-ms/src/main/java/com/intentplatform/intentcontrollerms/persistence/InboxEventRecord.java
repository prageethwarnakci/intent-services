package com.intentplatform.intentcontrollerms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import org.springframework.data.domain.Persistable;

/**
 * {@link Persistable#isNew()} always returns {@code true}: eventId is an externally-assigned id, so
 * without this override Spring Data JPA would route {@code repository.save()} through {@code
 * EntityManager.merge()} (an upsert) instead of {@code persist()}. A duplicate save under {@code
 * merge()} silently succeeds as an UPDATE instead of failing the unique-constrained {@code
 * event_id} primary key, which defeats the fail-fast idempotency guard {@link
 * IntentProjectionService} relies on to reject concurrent redelivery of the same event.
 */
@Entity
@Table(name = "inbox_event")
public class InboxEventRecord implements Persistable<String> {

  @Id
  @Column(name = "event_id", nullable = false, length = 128)
  private String eventId;

  @Column(name = "event_type", nullable = false, length = 128)
  private String eventType;

  @Column(name = "payload_body", nullable = false, length = 65535)
  private String payloadBody;

  @Column(name = "processed_at", nullable = false)
  private Instant processedAt;

  protected InboxEventRecord() {}

  public InboxEventRecord(String eventId, String eventType, String payloadBody) {
    this.eventId = Objects.requireNonNull(eventId, "eventId");
    this.eventType = Objects.requireNonNull(eventType, "eventType");
    this.payloadBody = Objects.requireNonNull(payloadBody, "payloadBody");
    this.processedAt = Instant.now();
  }

  @Override
  public String getId() {
    return eventId;
  }

  @Override
  public boolean isNew() {
    return true;
  }

  public String getEventId() {
    return eventId;
  }

  public String getEventType() {
    return eventType;
  }

  public String getPayloadBody() {
    return payloadBody;
  }

  public Instant getProcessedAt() {
    return processedAt;
  }
}
