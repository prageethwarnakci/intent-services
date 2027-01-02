package com.intentplatform.intentcontrollerms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "intent_version")
public class IntentVersionRecord {

  @Id
  @Column(name = "record_id", nullable = false, length = 36)
  private String recordId;

  @Column(name = "intent_id", nullable = false, length = 64)
  private String intentId;

  @Column(name = "version", nullable = false, length = 64)
  private String version;

  @Enumerated(EnumType.STRING)
  @Column(name = "version_lifecycle_status", nullable = false, length = 16)
  private IntentVersionLifecycleStatus versionLifecycleStatus;

  @Column(name = "intent_specification_id", length = 128)
  private String intentSpecificationId;

  @Column(name = "version_body", nullable = false, length = 65535)
  private String versionBody;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "activated_at")
  private Instant activatedAt;

  @Column(name = "terminated_at")
  private Instant terminatedAt;

  @Column(name = "retired_at")
  private Instant retiredAt;

  protected IntentVersionRecord() {}

  public IntentVersionRecord(
      String intentId,
      String version,
      IntentVersionLifecycleStatus versionLifecycleStatus,
      String intentSpecificationId,
      String versionBody) {
    this.intentId = Objects.requireNonNull(intentId, "intentId");
    this.version = Objects.requireNonNull(version, "version");
    this.versionLifecycleStatus =
        Objects.requireNonNull(versionLifecycleStatus, "versionLifecycleStatus");
    this.intentSpecificationId = intentSpecificationId;
    this.versionBody = Objects.requireNonNull(versionBody, "versionBody");
  }

  @PrePersist
  void prePersist() {
    if (recordId == null || recordId.isBlank()) {
      recordId = UUID.randomUUID().toString();
    }
    if (createdAt == null) {
      createdAt = Instant.now();
    }
  }

  public String getRecordId() {
    return recordId;
  }

  public String getIntentId() {
    return intentId;
  }

  public String getVersion() {
    return version;
  }

  public IntentVersionLifecycleStatus getVersionLifecycleStatus() {
    return versionLifecycleStatus;
  }

  public String getIntentSpecificationId() {
    return intentSpecificationId;
  }

  public String getVersionBody() {
    return versionBody;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getActivatedAt() {
    return activatedAt;
  }

  public Instant getTerminatedAt() {
    return terminatedAt;
  }

  public Instant getRetiredAt() {
    return retiredAt;
  }

  void transitionTo(IntentVersionLifecycleStatus status, Instant when) {
    this.versionLifecycleStatus = Objects.requireNonNull(status, "status");
    switch (status) {
      case ACTIVE -> this.activatedAt = when;
      case TERMINATED -> this.terminatedAt = when;
      case RETIRED -> this.retiredAt = when;
      default -> {}
    }
  }
}
