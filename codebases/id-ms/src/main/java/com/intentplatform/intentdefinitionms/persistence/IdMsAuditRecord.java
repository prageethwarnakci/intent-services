package com.intentplatform.intentdefinitionms.persistence;

import com.intentplatform.intentdefinitionms.authorization.GroupIdSyntax;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

@Entity
@Table(name = "id_ms_audit")
public class IdMsAuditRecord {

  private static final int GROUP_ID_MAX_LENGTH = 128;
  private static final int ROLES_MAX_LENGTH = 256;

  @Id
  @Column(name = "audit_id", nullable = false, length = 36)
  private String auditId;

  @Column(name = "audit_timestamp", nullable = false)
  private Instant auditTimestamp;

  @Column(name = "service", nullable = false, length = 64)
  private String service;

  @Column(name = "operation", nullable = false, length = 128)
  private String operation;

  @Column(name = "resource_id", length = 128)
  private String resourceId;

  @Column(name = "spec_key", length = 256)
  private String specKey;

  @Column(name = "version", length = IntentSpecificationRecord.VERSION_MAX_LENGTH)
  private String version;

  @Column(name = "previous_lifecycle_status", length = 32)
  private String previousLifecycleStatus;

  @Column(name = "new_lifecycle_status", length = 32)
  private String newLifecycleStatus;

  @Column(name = "correlation_id", length = 128)
  private String correlationId;

  @Column(name = "caller_identity", columnDefinition = "varchar")
  private String callerIdentity;

  @Column(name = "result", nullable = false, length = 32)
  private String result;

  @Column(name = "reason_code", length = 128)
  private String reasonCode;

  @Column(name = "group_id", length = GROUP_ID_MAX_LENGTH)
  private String groupId;

  @Column(name = "derived_roles", length = ROLES_MAX_LENGTH)
  private String derivedRoles;

  @Column(name = "token_roles", length = ROLES_MAX_LENGTH)
  private String tokenRoles;

  @Column(name = "peer_identity", length = 512)
  private String peerIdentity;

  @Column(name = "decision", length = 16)
  private String decision;

  @Column(name = "grant_source", length = 16)
  private String grantSource;

  @Column(name = "policy_version", length = 64)
  private String policyVersion;

  protected IdMsAuditRecord() {}

  public IdMsAuditRecord(
      String operation,
      String resourceId,
      String specKey,
      String version,
      String previousLifecycleStatus,
      String newLifecycleStatus,
      String correlationId,
      String callerIdentity,
      String result,
      String reasonCode) {
    this.operation = operation;
    this.resourceId = resourceId;
    this.specKey = specKey;
    this.version = version;
    this.previousLifecycleStatus = previousLifecycleStatus;
    this.newLifecycleStatus = newLifecycleStatus;
    this.correlationId = correlationId;
    this.callerIdentity = callerIdentity;
    this.result = result;
    this.reasonCode = reasonCode;
    this.service = "intent-definition-ms";
  }

  /**
   * Fills the seven group columns. The values the caller controls are bounded before they are
   * stored: the group id only when it matches the header syntax, never the raw value, and each role
   * set as its comma-joined names cut at the column length.
   */
  public void recordGroupDecision(
      String receivedGroupId,
      Collection<String> derivedRoles,
      Collection<String> tokenRoles,
      String peerIdentity,
      String decision,
      String grantSource,
      String policyVersion) {
    this.groupId = boundedGroupId(receivedGroupId);
    this.derivedRoles = joinedRoles(derivedRoles);
    this.tokenRoles = joinedRoles(tokenRoles);
    this.peerIdentity = peerIdentity;
    this.decision = decision;
    this.grantSource = grantSource;
    this.policyVersion = policyVersion;
  }

  private static String boundedGroupId(String receivedGroupId) {
    return GroupIdSyntax.isValid(receivedGroupId) ? receivedGroupId : null;
  }

  private static String joinedRoles(Collection<String> roles) {
    if (roles == null) {
      return null;
    }
    String joined = String.join(",", roles);
    return joined.length() > ROLES_MAX_LENGTH ? joined.substring(0, ROLES_MAX_LENGTH) : joined;
  }

  @PrePersist
  void prePersist() {
    if (auditId == null || auditId.isBlank()) {
      auditId = UUID.randomUUID().toString();
    }
    if (auditTimestamp == null) {
      auditTimestamp = Instant.now();
    }
    if (service == null || service.isBlank()) {
      service = "intent-definition-ms";
    }
  }

  public String getAuditId() {
    return auditId;
  }

  public String getOperation() {
    return operation;
  }

  public String getResourceId() {
    return resourceId;
  }

  public String getSpecKey() {
    return specKey;
  }

  public String getVersion() {
    return version;
  }

  public String getPreviousLifecycleStatus() {
    return previousLifecycleStatus;
  }

  public String getNewLifecycleStatus() {
    return newLifecycleStatus;
  }

  public String getCorrelationId() {
    return correlationId;
  }

  public String getCallerIdentity() {
    return callerIdentity;
  }

  public String getResult() {
    return result;
  }

  public String getReasonCode() {
    return reasonCode;
  }

  public String getGroupId() {
    return groupId;
  }

  public String getDerivedRoles() {
    return derivedRoles;
  }

  public String getTokenRoles() {
    return tokenRoles;
  }

  public String getPeerIdentity() {
    return peerIdentity;
  }

  public String getDecision() {
    return decision;
  }

  public String getGrantSource() {
    return grantSource;
  }

  public String getPolicyVersion() {
    return policyVersion;
  }
}
