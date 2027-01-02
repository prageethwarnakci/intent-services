package com.intentplatform.intentdefinitionms.error;

public class VersionConflictException extends RuntimeException {

  public static final String DEFAULT_REASON = "VERSION_CONFLICT";
  public static final String ACTIVE_LINEAGE_CONFLICT_REASON = "SPEC_KEY_ACTIVE_LINEAGE_CONFLICT";

  private final String reasonCode;

  public VersionConflictException(String message) {
    this(message, DEFAULT_REASON);
  }

  public VersionConflictException(String message, String reasonCode) {
    super(message);
    this.reasonCode = reasonCode;
  }

  public String getReasonCode() {
    return reasonCode;
  }
}
