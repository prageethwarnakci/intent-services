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
import java.util.UUID;

@Entity
@Table(name = "event_subscription")
public class EventSubscriptionRecord {

  @Id
  @Column(name = "record_id", nullable = false, length = 36)
  private String recordId;

  @Column(name = "subscription_id", nullable = false, unique = true, length = 128)
  private String subscriptionId;

  @Column(name = "callback_url", nullable = false, length = 1024)
  private String callbackUrl;

  @Column(name = "query_expression", length = 1024)
  private String queryExpression;

  @Enumerated(EnumType.STRING)
  @Column(name = "route_family", nullable = false, length = 32)
  private EventSubscriptionRouteFamily routeFamily;

  /**
   * The creating caller's token {@code sub}, stored exactly as received. Null for subscriptions
   * created before owner scoping existed; those are reachable by DEVOPS only. Never returned in a
   * response, header, webhook or log.
   */
  @Column(name = "owner_identity")
  private String ownerIdentity;

  @Column(name = "etag", nullable = false, length = 128)
  private String etag;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Column(name = "deleted_at")
  private Instant deletedAt;

  /**
   * CR-012: see the sibling {@code IntentRecord}'s {@code version} field javadoc for why {@code
   * etag} alone doesn't prevent a lost update between two concurrent unsafe requests that both
   * passed their own {@code If-Match} check.
   */
  @Version
  @Column(name = "version", nullable = false)
  private long version;

  protected EventSubscriptionRecord() {}

  public EventSubscriptionRecord(
      String subscriptionId,
      String callbackUrl,
      String queryExpression,
      EventSubscriptionRouteFamily routeFamily) {
    this(subscriptionId, callbackUrl, queryExpression, routeFamily, null);
  }

  public EventSubscriptionRecord(
      String subscriptionId,
      String callbackUrl,
      String queryExpression,
      EventSubscriptionRouteFamily routeFamily,
      String ownerIdentity) {
    this.ownerIdentity = ownerIdentity;
    this.subscriptionId = Objects.requireNonNull(subscriptionId, "subscriptionId");
    this.callbackUrl = Objects.requireNonNull(callbackUrl, "callbackUrl");
    this.queryExpression = queryExpression;
    this.routeFamily = Objects.requireNonNull(routeFamily, "routeFamily");
  }

  @PrePersist
  void prePersist() {
    Instant now = Instant.now();
    if (recordId == null || recordId.isBlank()) {
      recordId = UUID.randomUUID().toString();
    }
    if (etag == null || etag.isBlank()) {
      etag = "subscription-" + subscriptionId + "-v1";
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

  public EventSubscriptionRouteFamily getRouteFamily() {
    return routeFamily;
  }

  String getOwnerIdentity() {
    return ownerIdentity;
  }

  public String getEtag() {
    return etag;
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

  void markDeleted(Instant when) {
    this.deletedAt = Objects.requireNonNull(when, "when");
  }
}
