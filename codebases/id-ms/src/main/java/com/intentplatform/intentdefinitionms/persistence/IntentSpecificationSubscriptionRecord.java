package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "intent_specification_subscription")
public class IntentSpecificationSubscriptionRecord {

  @Id
  @Column(name = "record_id", nullable = false, length = 36)
  private String recordId;

  @Column(name = "subscription_id", nullable = false, unique = true, length = 128)
  private String subscriptionId;

  @Column(name = "callback_url", nullable = false, length = 1024)
  private String callbackUrl;

  @Column(name = "query_expression", nullable = false, length = 1024)
  private String queryExpression;

  @Column(name = "etag", nullable = false, length = 128)
  private String etag;

  @Column(name = "resource_body", nullable = false, length = 65535)
  private String resourceBody;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Column(name = "deleted_at")
  private Instant deletedAt;

  @Column(name = "owner_identity", columnDefinition = "varchar")
  private String ownerIdentity;

  protected IntentSpecificationSubscriptionRecord() {}

  public IntentSpecificationSubscriptionRecord(
      String subscriptionId,
      String callbackUrl,
      String queryExpression,
      String etag,
      String resourceBody) {
    this.subscriptionId = Objects.requireNonNull(subscriptionId, "subscriptionId");
    this.callbackUrl = Objects.requireNonNull(callbackUrl, "callbackUrl");
    this.queryExpression = Objects.requireNonNull(queryExpression, "queryExpression");
    this.etag = etag == null || etag.isBlank() ? "subscription-" + subscriptionId : etag;
    this.resourceBody = Objects.requireNonNull(resourceBody, "resourceBody");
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

  public String getCallbackUrl() {
    return callbackUrl;
  }

  public String getQueryExpression() {
    return queryExpression;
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

  public Instant getDeletedAt() {
    return deletedAt;
  }

  String getOwnerIdentity() {
    return ownerIdentity;
  }

  void setOwnerIdentity(String ownerIdentity) {
    this.ownerIdentity = ownerIdentity;
  }

  void setCallbackUrl(String callbackUrl) {
    this.callbackUrl = callbackUrl;
  }

  void setQueryExpression(String queryExpression) {
    this.queryExpression = queryExpression;
  }

  void setEtag(String etag) {
    this.etag = etag;
  }

  void setResourceBody(String resourceBody) {
    this.resourceBody = resourceBody;
  }

  void setDeletedAt(Instant deletedAt) {
    this.deletedAt = deletedAt;
  }
}
