package com.intentplatform.intentcontrollerms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;

@Entity
@Table(name = "intent_report")
public class IntentReportRecord {

  @Id
  @Column(name = "id", nullable = false, length = 64)
  private String id;

  @Column(name = "intent_id", nullable = false, length = 64)
  private String intentId;

  @Column(name = "report_body", nullable = false, length = 65535)
  private String reportBody;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected IntentReportRecord() {}

  public IntentReportRecord(String id, String intentId, String reportBody) {
    this.id = Objects.requireNonNull(id, "id");
    this.intentId = Objects.requireNonNull(intentId, "intentId");
    this.reportBody = Objects.requireNonNull(reportBody, "reportBody");
  }

  @PrePersist
  void prePersist() {
    if (createdAt == null) {
      createdAt = Instant.now();
    }
  }

  public String getId() {
    return id;
  }

  public String getIntentId() {
    return intentId;
  }

  public String getReportBody() {
    return reportBody;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }
}
