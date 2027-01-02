package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.math.BigInteger;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

@Entity
@Table(name = "intent_specification")
public class IntentSpecificationRecord {

  /** Maximum length of an official version string; matches the persisted version column size. */
  public static final int VERSION_MAX_LENGTH = 64;

  @Column(name = "spec_id", nullable = false, length = 128)
  private String specId;

  @Column(name = "spec_key", nullable = false, length = 256)
  private String specKey;

  @Column(name = "name", length = 512)
  private String name;

  @Column(name = "description", length = 4096)
  private String description;

  @Column(name = "is_bundle", nullable = false)
  private boolean isBundle;

  @Id
  @Column(name = "draft_id", nullable = false, length = 128)
  private String draftId;

  /** The whole version {@code v<MAJOR>.<MINOR>.<PATCH>} the author sent, stored as sent. */
  @Column(name = "version", nullable = false, length = VERSION_MAX_LENGTH)
  private String version;

  /** The NaaS identifier of the major track this definition belongs to. */
  @Column(name = "naas_id", nullable = false, length = 36)
  private String naasId;

  /** The major of the track, taken from the version of the create that opened it. */
  @Column(name = "naas_major_version", nullable = false, precision = 59, scale = 0)
  private BigInteger naasMajorVersion;

  /** The NaaS stage of this definition; a DRAFT starts at {@code In Study}. */
  @Column(name = "naas_lifecycle_status", nullable = false, length = 32)
  private String naasLifecycleStatus = NaasAttributeNames.STAGE_IN_STUDY;

  @Enumerated(EnumType.STRING)
  @Column(name = "lifecycle_status", nullable = false, length = 16)
  private SpecificationLifecycleStatus lifecycleStatus;

  @Column(name = "lineage_id", nullable = false, length = 128)
  private String lineageId;

  @Column(name = "etag", nullable = false, length = 256)
  private String etag;

  @Column(name = "resource_body", nullable = false, length = 65535)
  private String resourceBody;

  @Column(name = "valid_for_json", length = 65535)
  private String validForJson;

  @Column(name = "related_party_json", length = 65535)
  private String relatedPartyJson;

  @Column(name = "spec_characteristic_json", length = 65535)
  private String specCharacteristicJson;

  @Column(name = "expression_specification_json", length = 65535)
  private String expressionSpecificationJson;

  @Column(name = "target_entity_schema_json", length = 65535)
  private String targetEntitySchemaJson;

  @Column(name = "intent_behaviour_json", length = 65535)
  private String intentBehaviourJson;

  @Column(name = "intent_layer", length = 64)
  private String intentLayer;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Column(name = "activated_at")
  private Instant activatedAt;

  @Column(name = "retired_at")
  private Instant retiredAt;

  /**
   * The instant of the write in progress, set by {@link #stampWrite}; a flush of the write keeps
   * it.
   */
  @Transient private Instant stampedAt;

  protected IntentSpecificationRecord() {}

  public IntentSpecificationRecord(
      String specId,
      String specKey,
      String draftId,
      String version,
      SpecificationLifecycleStatus lifecycleStatus,
      String lineageId,
      String etag,
      String resourceBody,
      Instant activatedAt,
      Instant retiredAt) {
    this(
        specId,
        specKey,
        draftId,
        version,
        lifecycleStatus,
        lineageId,
        etag,
        resourceBody,
        activatedAt,
        retiredAt,
        null,
        null);
  }

  public IntentSpecificationRecord(
      String specId,
      String specKey,
      String draftId,
      String version,
      SpecificationLifecycleStatus lifecycleStatus,
      String lineageId,
      String etag,
      String resourceBody,
      Instant activatedAt,
      Instant retiredAt,
      String naasId,
      BigInteger naasMajorVersion) {
    this.naasId = naasId;
    this.naasMajorVersion = naasMajorVersion;
    this.specId = Objects.requireNonNull(specId, "specId");
    this.specKey = Objects.requireNonNull(specKey, "specKey");
    this.name = null;
    this.description = null;
    this.isBundle = false;
    this.draftId = Objects.requireNonNull(draftId, "draftId");
    this.version = version;
    this.lifecycleStatus = Objects.requireNonNull(lifecycleStatus, "lifecycleStatus");
    this.lineageId = lineageId == null || lineageId.isBlank() ? specId : lineageId;
    this.etag = etag == null || etag.isBlank() ? draftId : etag;
    this.resourceBody = Objects.requireNonNull(resourceBody, "resourceBody");
    this.activatedAt = activatedAt;
    this.retiredAt = retiredAt;
  }

  /**
   * The instant of the next write of this row: the clock truncated to the microsecond the database
   * keeps, and never before the instant of the last write plus one microsecond, so two writes in
   * one tick, or a clock that has gone back, still give a later {@code lastUpdate}.
   */
  public Instant nextWriteInstant() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    if (updatedAt != null && !now.isAfter(updatedAt)) {
      return updatedAt.plus(1, ChronoUnit.MICROS);
    }
    return now;
  }

  /**
   * Carries the instant of the write to the row: the next save stores it as {@code updatedAt}, and
   * as {@code createdAt} for a row that has none, so the body, the row and the header agree.
   */
  void stampWrite(Instant instant) {
    this.stampedAt = instant;
    this.updatedAt = instant;
    if (createdAt == null) {
      createdAt = instant;
    }
  }

  @PrePersist
  void prePersist() {
    // A stamped row keeps the instant of its write: the copy a save of a new row makes has the
    // stamped createdAt and updatedAt, though not the transient marker.
    Instant now = Instant.now();
    if (lineageId == null || lineageId.isBlank()) {
      lineageId = specId;
    }
    if (etag == null || etag.isBlank()) {
      etag = draftId;
    }
    if (createdAt == null) {
      createdAt = now;
    }
    if (updatedAt == null) {
      updatedAt = now;
    }
  }

  @PreUpdate
  void preUpdate() {
    updatedAt = stampedAt != null ? stampedAt : Instant.now();
  }

  public String getSpecId() {
    return specId;
  }

  public String getSpecKey() {
    return specKey;
  }

  public String getName() {
    return name;
  }

  public String getDescription() {
    return description;
  }

  public boolean isBundle() {
    return isBundle;
  }

  public String getDraftId() {
    return draftId;
  }

  public String getVersion() {
    return version;
  }

  public String getNaasId() {
    return naasId;
  }

  public BigInteger getNaasMajorVersion() {
    return naasMajorVersion;
  }

  public String getNaasLifecycleStatus() {
    return naasLifecycleStatus;
  }

  public SpecificationLifecycleStatus getLifecycleStatus() {
    return lifecycleStatus;
  }

  public String getLineageId() {
    return lineageId;
  }

  public String getEtag() {
    return etag;
  }

  public String getResourceBody() {
    return resourceBody;
  }

  public String getValidForJson() {
    return validForJson;
  }

  public String getRelatedPartyJson() {
    return relatedPartyJson;
  }

  public String getSpecCharacteristicJson() {
    return specCharacteristicJson;
  }

  public String getExpressionSpecificationJson() {
    return expressionSpecificationJson;
  }

  public String getTargetEntitySchemaJson() {
    return targetEntitySchemaJson;
  }

  public String getIntentBehaviourJson() {
    return intentBehaviourJson;
  }

  public String getIntentLayer() {
    return intentLayer;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public Instant getActivatedAt() {
    return activatedAt;
  }

  public Instant getRetiredAt() {
    return retiredAt;
  }

  void setVersion(String version) {
    this.version = version;
  }

  void setNaasLifecycleStatus(String naasLifecycleStatus) {
    this.naasLifecycleStatus = naasLifecycleStatus;
  }

  void setLifecycleStatus(SpecificationLifecycleStatus lifecycleStatus) {
    this.lifecycleStatus = lifecycleStatus;
  }

  void setLineageId(String lineageId) {
    this.lineageId = lineageId;
  }

  void setEtag(String etag) {
    this.etag = etag;
  }

  void setResourceBody(String resourceBody) {
    this.resourceBody = resourceBody;
  }

  void syncGovernedFieldsFrom(ObjectNode body) {
    this.name = textValue(body, "name");
    this.description = textValue(body, "description");
    this.isBundle =
        body != null && body.hasNonNull("isBundle") && body.path("isBundle").asBoolean(false);
    this.validForJson = jsonValue(body, "validFor");
    this.relatedPartyJson = jsonValue(body, "relatedParty");
    this.specCharacteristicJson = jsonValue(body, "specCharacteristic");
    this.expressionSpecificationJson = jsonValue(body, "expressionSpecification");
    this.targetEntitySchemaJson = jsonValue(body, "targetEntitySchema");
    this.intentBehaviourJson = jsonValue(body, "intentBehaviour");
    this.intentLayer = textValue(body, "intentLayer");
  }

  void setActivatedAt(Instant activatedAt) {
    this.activatedAt = activatedAt;
  }

  void setRetiredAt(Instant retiredAt) {
    this.retiredAt = retiredAt;
  }

  void touchUpdatedAt(Instant updatedAt) {
    this.updatedAt = updatedAt;
  }

  private String textValue(ObjectNode body, String fieldName) {
    if (body == null || !body.hasNonNull(fieldName)) {
      return null;
    }
    return body.path(fieldName).asText();
  }

  private String jsonValue(ObjectNode body, String fieldName) {
    if (body == null || !body.hasNonNull(fieldName)) {
      return null;
    }
    JsonNode value = body.get(fieldName);
    return value == null || value.isNull() ? null : value.toString();
  }
}
