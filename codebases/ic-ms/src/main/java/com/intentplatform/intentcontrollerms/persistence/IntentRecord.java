package com.intentplatform.intentcontrollerms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;

@Entity
@Table(name = "intent")
public class IntentRecord {

  @Id
  @Column(name = "id", nullable = false, length = 64)
  private String id;

  @Column(name = "projected_version", length = 64)
  private String projectedVersion;

  @Enumerated(EnumType.STRING)
  @Column(name = "lifecycle_status", nullable = false, length = 16)
  private IntentLifecycleStatus lifecycleStatus;

  @Column(name = "is_bundle", nullable = false)
  private boolean isBundle;

  @Column(name = "status_reason", length = 1024)
  private String statusReason;

  @Column(name = "status_change_date")
  private Instant statusChangeDate;

  @Column(name = "intent_specification_id", length = 128)
  private String intentSpecificationId;

  @Column(name = "etag", nullable = false, length = 128)
  private String etag;

  @Column(name = "resource_body", nullable = false, length = 65535)
  private String resourceBody;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Column(name = "terminated_at")
  private Instant terminatedAt;

  /**
   * CR-012: {@code etag} above is the API-facing business identifier for {@code If-Match}, but by
   * itself it doesn't prevent two concurrent unsafe requests that both read the same pre-conflict
   * etag from both passing their own {@code If-Match} check and one silently overwriting the
   * other's write -- the etag comparison and the eventual {@code save()} aren't atomic with each
   * other. This JPA-managed version column makes the UPDATE itself conditional on the row not
   * having changed since it was read (Hibernate adds {@code WHERE version = ?}), so a genuine race
   * throws {@link org.springframework.orm.ObjectOptimisticLockingFailureException} instead of
   * applying a lost update.
   */
  @Version
  @Column(name = "version", nullable = false)
  private long version;

  protected IntentRecord() {}

  public IntentRecord(
      String id,
      IntentLifecycleStatus lifecycleStatus,
      boolean isBundle,
      String statusReason,
      String intentSpecificationId,
      String resourceBody) {
    this.id = Objects.requireNonNull(id, "id");
    this.lifecycleStatus = Objects.requireNonNull(lifecycleStatus, "lifecycleStatus");
    this.isBundle = isBundle;
    this.statusReason = statusReason;
    this.intentSpecificationId = intentSpecificationId;
    this.resourceBody = Objects.requireNonNull(resourceBody, "resourceBody");
  }

  @PrePersist
  void prePersist() {
    Instant now = Instant.now();
    if (etag == null || etag.isBlank()) {
      etag = "intent-" + id + "-v1";
    }
    if (createdAt == null) {
      createdAt = now;
    }
    if (statusChangeDate == null) {
      statusChangeDate = now;
    }
    updatedAt = now;
  }

  @PreUpdate
  void preUpdate() {
    updatedAt = Instant.now();
  }

  public String getId() {
    return id;
  }

  public String getProjectedVersion() {
    return projectedVersion;
  }

  public IntentLifecycleStatus getLifecycleStatus() {
    return lifecycleStatus;
  }

  public boolean isBundle() {
    return isBundle;
  }

  public String getStatusReason() {
    return statusReason;
  }

  public Instant getStatusChangeDate() {
    return statusChangeDate;
  }

  public String getIntentSpecificationId() {
    return intentSpecificationId;
  }

  public String getEtag() {
    return etag;
  }

  public String getResourceBody() {
    return resourceBody;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public Instant getTerminatedAt() {
    return terminatedAt;
  }

  void projectLifecycle(
      IntentLifecycleStatus lifecycleStatus, String statusReason, Instant statusChangeDate) {
    this.lifecycleStatus = Objects.requireNonNull(lifecycleStatus, "lifecycleStatus");
    this.statusReason = statusReason;
    this.statusChangeDate = Objects.requireNonNull(statusChangeDate, "statusChangeDate");
  }

  void setProjectedVersion(String projectedVersion) {
    this.projectedVersion = projectedVersion;
  }

  void setEtag(String etag) {
    this.etag = Objects.requireNonNull(etag, "etag");
  }

  void setResourceBody(String resourceBody) {
    this.resourceBody = Objects.requireNonNull(resourceBody, "resourceBody");
  }

  void setTerminatedAt(Instant terminatedAt) {
    this.terminatedAt = terminatedAt;
  }

  void generateNextEtag() {
    String current = this.etag == null ? "intent-" + id + "-v0" : this.etag;
    int lastDash = current.lastIndexOf("-v");
    int nextVersion = 1;
    if (lastDash >= 0) {
      try {
        nextVersion = Integer.parseInt(current.substring(lastDash + 2)) + 1;
      } catch (NumberFormatException ignored) {
        nextVersion = 1;
      }
    }
    this.etag = "intent-" + id + "-v" + nextVersion;
  }
}
