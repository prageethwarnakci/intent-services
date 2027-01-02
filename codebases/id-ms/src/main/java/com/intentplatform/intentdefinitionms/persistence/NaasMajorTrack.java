package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigInteger;
import java.util.Objects;

/**
 * One NaaS major of a {@code specKey} (ID MS Design Brief section 5.3). The track holds the ID MS
 * {@code id} its definitions share, the {@code naasId} of the major and the major number. It is
 * unique on {@code (specKey, naasMajorVersion)} and on {@code naasId}, so a {@code naasId} is
 * claimed by one {@code specKey} and one major, and the database refuses a second claim.
 *
 * <p>The version and stage NaaS last accepted are not held here; the change that builds activation
 * and retirement adds them.
 */
@Entity
@Table(name = "naas_major_track")
public class NaasMajorTrack {

  @Id
  @Column(name = "spec_id", nullable = false, length = 128)
  private String specId;

  @Column(name = "spec_key", nullable = false, length = 256)
  private String specKey;

  @Column(name = "naas_id", nullable = false, length = 36)
  private String naasId;

  @Column(name = "naas_major_version", nullable = false, precision = 59, scale = 0)
  private BigInteger naasMajorVersion;

  protected NaasMajorTrack() {}

  public NaasMajorTrack(String specId, String specKey, String naasId, BigInteger naasMajorVersion) {
    this.specId = Objects.requireNonNull(specId, "specId");
    this.specKey = Objects.requireNonNull(specKey, "specKey");
    this.naasId = Objects.requireNonNull(naasId, "naasId");
    this.naasMajorVersion = Objects.requireNonNull(naasMajorVersion, "naasMajorVersion");
  }

  public String getSpecId() {
    return specId;
  }

  public String getSpecKey() {
    return specKey;
  }

  public String getNaasId() {
    return naasId;
  }

  public BigInteger getNaasMajorVersion() {
    return naasMajorVersion;
  }
}
